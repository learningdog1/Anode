package com.nodeseek.app.data.restock.remote

import com.nodeseek.app.data.remote.RemoteHostSshExecutor
import com.nodeseek.app.data.remote.RemoteOperationSession
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.StockAnalysisResult
import com.nodeseek.app.domain.restock.remote.RemoteDaemonConfigDto
import com.nodeseek.app.domain.restock.remote.RemoteDaemonStateDto
import com.nodeseek.app.domain.restock.remote.RemoteEnvProbeResult
import com.nodeseek.app.domain.restock.remote.RemoteFlareSolverrDto
import com.nodeseek.app.domain.restock.remote.RemotePullResult
import com.nodeseek.app.domain.restock.remote.RemoteRestockGateway
import com.nodeseek.app.domain.restock.remote.RemoteRestockWaveEventDto
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshMultiplexedSessionTransport
import com.nodeseek.app.domain.ssh.SshSftpTransport
import com.nodeseek.app.domain.ssh.SshTransport
import com.nodeseek.app.domain.ssh.SshVaultRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/**
 * Production [RemoteRestockGateway] implementation orchestrating the cloud-hosted Python 3 restock
 * daemon (`anode_restockd.py`) over Direct SSH (multiplexed session + SFTP) or Probe Panel
 * WebSocket Terminal (`PANEL_TERMINAL`), backed by the shared [RemoteHostSshExecutor] so Restock
 * and Telegram Cloud Monitor share the same per-VPS lock registry and transport hardening.
 */
class RemoteRestockSshManager(
    private val vaultRepository: SshVaultRepository,
    private val sshTransport: SshTransport,
    private val sftpTransport: SshSftpTransport? = sshTransport as? SshSftpTransport,
    private val panelTerminalTransport: SshTransport? = null,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val commandTimeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MILLIS,
    private val stageTimeoutMillis: Long = maxOf(commandTimeoutMillis, DEFAULT_STAGE_TIMEOUT_MILLIS),
    private val flareSolverrDeployTimeoutMillis: Long = FLARESOLVERR_DEPLOY_TIMEOUT_MILLIS,
    private val multiplexedTransport: SshMultiplexedSessionTransport? =
        sshTransport as? SshMultiplexedSessionTransport,
    private val maxHandshakeRetries: Int = DEFAULT_MAX_HANDSHAKE_RETRIES,
    private val retryDelayMillis: Long = DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS,
) : RemoteRestockGateway {

    private val executor = RemoteHostSshExecutor(
        vaultRepository = vaultRepository,
        sshTransport = sshTransport,
        sftpTransport = sftpTransport,
        panelTerminalTransport = panelTerminalTransport,
        clockMillis = clockMillis,
        commandTimeoutMillis = commandTimeoutMillis,
        multiplexedTransport = multiplexedTransport,
        maxHandshakeRetries = maxHandshakeRetries,
        retryDelayMillis = retryDelayMillis,
    )

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        prettyPrint = false
    }

    override suspend fun probeEnvironment(serverId: String): Result<RemoteEnvProbeResult> =
        executor.runGatewayCall {
            executor.withRemoteSession(serverId = serverId) { session ->
                executeEnvironmentProbe(session)
            }
        }

    override suspend fun deployOrUpgradeDaemon(
        serverId: String,
        config: RemoteDaemonConfigDto,
        initialState: RemoteDaemonStateDto?,
    ): Result<RemoteEnvProbeResult> = executor.runGatewayCall {
        executor.withRemoteSession(serverId = serverId) { session ->
            val preProbe = executeEnvironmentProbe(session)
            if (!preProbe.python3Available) {
                val verHint = preProbe.pythonVersion.takeIf { it.isNotBlank() }?.let { "（当前版本 $it）" }.orEmpty()
                throw IllegalStateException("目标主机未安装 Python 3.8+$verHint，无法部署云端补货守护进程")
            }

            val needsScriptUpload =
                preProbe.installedScriptVersion != RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION

            if (session.supportsSftp) {
                val prepResult = session.exec(
                    command = RemoteRestockDaemonScriptBuilder.buildPrepareDirectoryScript(),
                    timeoutMillis = commandTimeoutMillis,
                )
                if (prepResult.exitCode != 0) {
                    throw IllegalStateException(
                        "初始化远端目录 ~/.anode/restock 失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
                    )
                }
            }

            val normalizedConfig = config.normalized()
            val secretTokens = collectConfigSecrets(normalizedConfig)
            val configBytes = json.encodeToString(normalizedConfig).toByteArray(StandardCharsets.UTF_8)
            val stateBytes = initialState?.let {
                json.encodeToString(it).toByteArray(StandardCharsets.UTF_8)
            }
            val scriptBytes = if (needsScriptUpload) {
                RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript().toByteArray(StandardCharsets.UTF_8)
            } else {
                null
            }

            val filesToStage = buildList {
                if (scriptBytes != null) {
                    add(
                        RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                            fileName = ".${RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.tmp",
                            payloadBytes = scriptBytes,
                            modeOctal = "600",
                        ),
                    )
                }
                add(
                    RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                        fileName = ".${RemoteRestockDaemonScriptBuilder.REMOTE_CONFIG_NAME}.tmp",
                        payloadBytes = configBytes,
                        modeOctal = "600",
                    ),
                )
                if (stateBytes != null) {
                    add(
                        RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                            fileName = ".${RemoteRestockDaemonScriptBuilder.REMOTE_STATE_NAME}.tmp",
                            payloadBytes = stateBytes,
                            modeOctal = "600",
                        ),
                    )
                }
            }
            val installScript = RemoteRestockDaemonScriptBuilder.buildInstallAndStartDaemonScript(
                promoteScriptTmp = needsScriptUpload,
                promoteConfigTmp = true,
                promoteStateTmp = stateBytes != null,
            )
            val installResult = if (session.supportsSftp) {
                stageRemoteFiles(session, filesToStage, secretTokens)
                session.exec(
                    command = installScript,
                    timeoutMillis = commandTimeoutMillis,
                )
            } else {
                val stageScript = RemoteRestockDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                session.exec(
                    command = "$stageScript\n$installScript",
                    timeoutMillis = stageTimeoutMillis,
                )
            }
            if (installResult.exitCode != 0) {
                throw IllegalStateException(
                    "部署或启动云端守护进程失败（exit=${installResult.exitCode}）：${installResult.cleanTailRedacted(secretTokens)}",
                )
            }

            val postProbe = RemoteRestockDaemonScriptBuilder.parseEnvironmentProbeOutput(installResult.output)
                ?: executeEnvironmentProbe(session)
            if (!postProbe.isDaemonRunning) {
                throw IllegalStateException(
                    "云端守护进程部署后未能保持运行状态（keepAlive=${postProbe.keepAliveMode.badgeLabel}），请检查远端日志 ~/.anode/restock/daemon.log",
                )
            }
            postProbe
        }
    }

    override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> =
        executor.runGatewayCall {
            executor.withRemoteSession(serverId = serverId) { session ->
                val exec = session.exec(
                    command = RemoteRestockDaemonScriptBuilder.buildDeployLoopbackFlareSolverrScript(),
                    timeoutMillis = flareSolverrDeployTimeoutMillis,
                )
                if (exec.exitCode != 0) {
                    throw IllegalStateException(
                        "部署本机回环 FlareSolverr 失败（exit=${exec.exitCode}）：${exec.cleanTail}",
                    )
                }
            }
        }

    override suspend fun pushConfigAndReload(
        serverId: String,
        config: RemoteDaemonConfigDto,
    ): Result<Unit> = executor.runGatewayCall {
        executor.withRemoteSession(serverId = serverId) { session ->
            val prepResult = session.exec(
                command = RemoteRestockDaemonScriptBuilder.buildPrepareDirectoryScript(),
                timeoutMillis = commandTimeoutMillis,
            )
            if (prepResult.exitCode != 0) {
                throw IllegalStateException(
                    "准备远端配置目录失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
                )
            }

            val detectedVersion = RemoteRestockDaemonScriptBuilder.parsePrepareScriptVersion(prepResult.output)
            val needsScriptUpgrade =
                detectedVersion != RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION

            val normalizedConfig = config.normalized()
            val secretTokens = collectConfigSecrets(normalizedConfig)
            val configBytes = json.encodeToString(normalizedConfig).toByteArray(StandardCharsets.UTF_8)
            val scriptBytes = if (needsScriptUpgrade) {
                RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript().toByteArray(StandardCharsets.UTF_8)
            } else {
                null
            }
            val filesToStage = buildList {
                if (scriptBytes != null) {
                    add(
                        RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                            fileName = ".${RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.tmp",
                            payloadBytes = scriptBytes,
                            modeOctal = "600",
                        ),
                    )
                }
                add(
                    RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                        fileName = ".${RemoteRestockDaemonScriptBuilder.REMOTE_CONFIG_NAME}.tmp",
                        payloadBytes = configBytes,
                        modeOctal = "600",
                    ),
                )
            }

            if (session.supportsSftp) {
                stageRemoteFiles(session, filesToStage, secretTokens)
                val reloadResult = session.exec(
                    command = RemoteRestockDaemonScriptBuilder.buildPromoteConfigAndReloadScript(
                        promoteScriptTmp = needsScriptUpgrade,
                    ),
                    timeoutMillis = commandTimeoutMillis,
                )
                if (reloadResult.exitCode != 0) {
                    throw IllegalStateException(
                        "热更远端配置失败（exit=${reloadResult.exitCode}）：${reloadResult.cleanTailRedacted(secretTokens)}",
                    )
                }
            } else {
                val stageScript = RemoteRestockDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                val promoteScript = RemoteRestockDaemonScriptBuilder.buildPromoteConfigAndReloadScript(
                    promoteScriptTmp = needsScriptUpgrade,
                )
                val combinedResult = session.exec(
                    command = "$stageScript\n$promoteScript",
                    timeoutMillis = stageTimeoutMillis,
                )
                if (combinedResult.exitCode != 0) {
                    throw IllegalStateException(
                        "热更远端配置失败（exit=${combinedResult.exitCode}）：${combinedResult.cleanTailRedacted(secretTokens)}",
                    )
                }
            }
        }
    }

    override suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long,
    ): Result<RemotePullResult> = executor.runGatewayCall {
        executor.withRemoteSession(serverId = serverId) { session ->
            val useSftp = session.supportsSftp
            val statusExec = session.exec(
                command = RemoteRestockDaemonScriptBuilder.buildPullStatusScript(
                    includePayloads = !useSftp,
                    afterEpochMillis = afterEpochMillis,
                ),
                timeoutMillis = commandTimeoutMillis,
            )
            val pullStatus = RemoteRestockDaemonScriptBuilder.parsePullStatusOutput(statusExec.output)
                ?: throw IllegalStateException(
                    "无法解析远端守护进程状态（exit=${statusExec.exitCode}）：${statusExec.cleanTail}",
                )

            var parsedState: RemoteDaemonStateDto? = null
            var parsedEvents: List<RemoteRestockWaveEventDto> = emptyList()

            if (useSftp) {
                session.withSftp(timeoutMillis = commandTimeoutMillis) { client ->
                    val remoteDir = resolveRemoteRestockDir(client.homeDirectory)
                    val stateText = executor.readOptionalRemoteText(
                        client = client,
                        remotePath = "$remoteDir/${RemoteRestockDaemonScriptBuilder.REMOTE_STATE_NAME}",
                        tailIfLarger = false,
                    )
                    parsedState = decodeOptionalState(stateText)

                    val eventsText = executor.readOptionalRemoteText(
                        client = client,
                        remotePath = "$remoteDir/${RemoteRestockDaemonScriptBuilder.REMOTE_EVENTS_NAME}",
                        tailIfLarger = true,
                    )
                    parsedEvents = decodeFilteredEvents(eventsText, afterEpochMillis)
                }
            } else {
                val stateText = RemoteRestockDaemonScriptBuilder.extractMarkedGzipBase64Text(
                    rawOutput = statusExec.output,
                    beginMarker = RemoteRestockDaemonScriptBuilder.STATE_B64_BEGIN_MARKER,
                    endMarker = RemoteRestockDaemonScriptBuilder.STATE_B64_END_MARKER,
                )
                parsedState = decodeOptionalState(stateText)

                val eventsText = RemoteRestockDaemonScriptBuilder.extractMarkedGzipBase64Text(
                    rawOutput = statusExec.output,
                    beginMarker = RemoteRestockDaemonScriptBuilder.EVENTS_B64_BEGIN_MARKER,
                    endMarker = RemoteRestockDaemonScriptBuilder.EVENTS_B64_END_MARKER,
                )
                parsedEvents = decodeFilteredEvents(eventsText, afterEpochMillis)
            }

            RemotePullResult(
                daemonRunning = pullStatus.daemonRunning,
                keepAliveMode = pullStatus.keepAliveMode,
                state = parsedState,
                events = parsedEvents,
                localFlareSolverrReachable = pullStatus.localFlareSolverrReachable,
                installedScriptVersion = pullStatus.installedScriptVersion,
                serverNowEpochMillis = pullStatus.serverNowEpochMillis,
            )
        }
    }

    override suspend fun probeUrlViaRemote(
        serverId: String,
        rawUrl: String,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
        flareSolverr: RemoteFlareSolverrDto,
    ): Result<StockAnalysisResult> = executor.runGatewayCall {
        val normalizedFs = flareSolverr.normalized()
        val fsSecrets = RemoteHostSshExecutor.extractProxyCredentialTokens(normalizedFs.baseUrl)
        val payloadJson = json.encodeToString(
            RemoteProbeUrlRequestPayload(
                rawUrl = rawUrl,
                customInStockKeyword = customInStockKeyword,
                customOutOfStockKeyword = customOutOfStockKeyword,
                flareSolverr = normalizedFs,
            ),
        )
        val b64Payload = Base64.getEncoder()
            .encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))

        val effectiveTimeout = if (normalizedFs.isConfigured) {
            maxOf(commandTimeoutMillis, normalizedFs.maxTimeoutMillis.toLong() + 70_000L)
        } else {
            commandTimeoutMillis
        }

        executor.withRemoteSession(serverId = serverId) { session ->
            val prepResult = session.exec(
                command = RemoteRestockDaemonScriptBuilder.buildPrepareDirectoryScript(),
                timeoutMillis = commandTimeoutMillis,
            )
            if (prepResult.exitCode != 0) {
                throw IllegalStateException(
                    "准备远端探测环境失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
                )
            }
            val detectedVersion = RemoteRestockDaemonScriptBuilder.parsePrepareScriptVersion(prepResult.output)
            val needsScriptUpgrade =
                detectedVersion != RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION

            val exec = if (needsScriptUpgrade) {
                val scriptBytes = RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript()
                    .toByteArray(StandardCharsets.UTF_8)
                val probeTmpName =
                    ".${RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.probe.${UUID.randomUUID().toString().replace("-", "").take(12)}.tmp"
                val filesToStage = listOf(
                    RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                        fileName = probeTmpName,
                        payloadBytes = scriptBytes,
                        modeOctal = "600",
                    ),
                )
                if (session.supportsSftp) {
                    stageRemoteFiles(session, filesToStage, fsSecrets)
                    session.exec(
                        command = RemoteRestockDaemonScriptBuilder.buildProbeUrlCommand(
                            base64Payload = b64Payload,
                            promoteScriptTmp = true,
                            stagedScriptTmpName = probeTmpName,
                        ),
                        timeoutMillis = effectiveTimeout,
                    )
                } else {
                    val cleanupTrap =
                        """trap 'rm -f "${'$'}HOME/${RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/$probeTmpName" 2>/dev/null || true' EXIT HUP INT TERM"""
                    val stageScript = RemoteRestockDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                    val probeScript = RemoteRestockDaemonScriptBuilder.buildProbeUrlCommand(
                        base64Payload = b64Payload,
                        promoteScriptTmp = true,
                        stagedScriptTmpName = probeTmpName,
                    )
                    session.exec(
                        command = "$cleanupTrap\n$stageScript\nset +e\n$probeScript",
                        timeoutMillis = maxOf(stageTimeoutMillis, effectiveTimeout),
                    )
                }
            } else {
                session.exec(
                    command = RemoteRestockDaemonScriptBuilder.buildProbeUrlCommand(
                        base64Payload = b64Payload,
                        promoteScriptTmp = false,
                    ),
                    timeoutMillis = effectiveTimeout,
                )
            }
            if (exec.exitCode != 0) {
                throw IllegalStateException(
                    "远端商品探测失败（exit=${exec.exitCode}）：${exec.cleanTailRedacted(fsSecrets)}",
                )
            }

            val extractedJson = RemoteRestockDaemonScriptBuilder.extractMarkedJsonPayload(exec.output)
                ?: RemoteRestockDaemonScriptBuilder.stripAnsi(exec.output).trim()
                    .takeIf { it.startsWith("{") && it.endsWith("}") }
                ?: throw IllegalStateException("远端探测未返回有效的 JSON 分析结果")

            val dto = json.decodeFromString<RemoteProbeUrlResponsePayload>(extractedJson)
            dto.toDomain(fallbackRawUrl = rawUrl, fallbackClockMillis = clockMillis())
        }
    }

    override suspend fun sendRemoteTestPush(
        serverId: String,
        config: RemoteDaemonConfigDto,
    ): Result<Unit> = executor.runGatewayCall {
        val normalized = config.normalized()
        if (!normalized.pushChannels.hasAnyConfiguredChannel) {
            throw IllegalArgumentException("请先启用并配置至少一个推送通道（Telegram / Bark / Webhook）")
        }

        val secretTokens = collectConfigSecrets(normalized)
        val testConfigBytes = json.encodeToString(normalized).toByteArray(StandardCharsets.UTF_8)
        val testScriptTmpName =
            ".${RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.testpush.${UUID.randomUUID().toString().replace("-", "").take(12)}.tmp"

        executor.withRemoteSession(serverId = serverId) { session ->
            val exec = if (session.supportsSftp) {
                val prepResult = session.exec(
                    command = RemoteRestockDaemonScriptBuilder.buildPrepareDirectoryScript(),
                    timeoutMillis = commandTimeoutMillis,
                )
                if (prepResult.exitCode != 0) {
                    throw IllegalStateException(
                        "初始化远端测试环境失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
                    )
                }
                val detectedVersion = RemoteRestockDaemonScriptBuilder.parsePrepareScriptVersion(prepResult.output)
                val needsScriptUpload =
                    detectedVersion != RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION
                val filesToStage = buildList {
                    if (needsScriptUpload) {
                        add(
                            RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                                fileName = testScriptTmpName,
                                payloadBytes = RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript()
                                    .toByteArray(StandardCharsets.UTF_8),
                                modeOctal = "600",
                            ),
                        )
                    }
                    add(
                        RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                            fileName = RemoteRestockDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME,
                            payloadBytes = testConfigBytes,
                            modeOctal = "600",
                        ),
                    )
                }
                stageRemoteFiles(session, filesToStage, secretTokens)
                try {
                    session.exec(
                        command = RemoteRestockDaemonScriptBuilder.buildTestPushCommand(
                            promoteScriptTmp = needsScriptUpload,
                            useTempConfig = true,
                            stagedScriptTmpName = testScriptTmpName,
                        ),
                        timeoutMillis = commandTimeoutMillis,
                    )
                } finally {
                    withContext(NonCancellable) {
                        runCatching {
                            session.withSftp(timeoutMillis = CLEANUP_SFTP_TIMEOUT_MILLIS) { client ->
                                val remoteDir = resolveRemoteRestockDir(client.homeDirectory)
                                runCatching {
                                    client.delete(
                                        "$remoteDir/${RemoteRestockDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME}",
                                        isDirectory = false,
                                    )
                                }
                                if (needsScriptUpload) {
                                    runCatching {
                                        client.delete(
                                            "$remoteDir/$testScriptTmpName",
                                            isDirectory = false,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                val filesToStage = listOf(
                    RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                        fileName = testScriptTmpName,
                        payloadBytes = RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript()
                            .toByteArray(StandardCharsets.UTF_8),
                        modeOctal = "600",
                    ),
                    RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                        fileName = RemoteRestockDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME,
                        payloadBytes = testConfigBytes,
                        modeOctal = "600",
                    ),
                )
                val cleanupTrap =
                    """trap 'rm -f "${'$'}HOME/${RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/${RemoteRestockDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME}" "${'$'}HOME/${RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/$testScriptTmpName" 2>/dev/null || true' EXIT HUP INT TERM"""
                val stageScript = RemoteRestockDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                val testPushScript = RemoteRestockDaemonScriptBuilder.buildTestPushCommand(
                    promoteScriptTmp = true,
                    useTempConfig = true,
                    stagedScriptTmpName = testScriptTmpName,
                )
                session.exec(
                    command = "$cleanupTrap\n$stageScript\nset +e\n$testPushScript",
                    timeoutMillis = stageTimeoutMillis,
                )
            }

            val parsed = RemoteRestockDaemonScriptBuilder.parseTestPushOutput(exec.output)
            if (exec.exitCode != 0 || parsed == null || !parsed.first) {
                val rawDetail = parsed?.second?.takeIf { it.isNotBlank() }
                    ?: exec.cleanTailRedacted(secretTokens).takeIf { it != "无输出" }
                    ?: "远端未返回测试推送结果标记"
                throw IllegalStateException("远端测试推送失败：${redactSecrets(rawDetail, normalized)}")
            }
        }
    }

    override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = executor.runGatewayCall {
        executor.withRemoteSession(serverId = serverId) { session ->
            val exec = session.exec(
                command = RemoteRestockDaemonScriptBuilder.buildUninstallAndWipeScript(),
                timeoutMillis = commandTimeoutMillis,
            )
            if (exec.exitCode != 0) {
                throw IllegalStateException(
                    "卸载并擦除远端守护文件失败（exit=${exec.exitCode}）：${exec.cleanTail}",
                )
            }
        }
    }

    override suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        config: RemoteDaemonConfigDto,
    ): Result<RemoteEnvProbeResult> {
        val cleanFromId = fromServerId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanToId = toServerId.trim()
        if (cleanToId.isEmpty()) {
            return Result.failure(IllegalArgumentException("目标托管服务器 ID 不能为空"))
        }
        if (cleanFromId == cleanToId) {
            return deployOrUpgradeDaemon(serverId = cleanToId, config = config, initialState = null)
        }

        val carriedState: RemoteDaemonStateDto? = if (cleanFromId != null) {
            pullStateAndEvents(serverId = cleanFromId, afterEpochMillis = Long.MAX_VALUE)
                .getOrNull()
                ?.state
        } else {
            null
        }

        val deployResult = deployOrUpgradeDaemon(
            serverId = cleanToId,
            config = config,
            initialState = carriedState,
        )
        if (deployResult.isFailure) {
            return deployResult
        }

        val deployedProbe = deployResult.getOrThrow()
        if (cleanFromId != null) {
            val wipeResult = uninstallAndWipe(cleanFromId)
            if (wipeResult.isFailure) {
                val wipeErr = wipeResult.exceptionOrNull()?.message?.trim().orEmpty()
                    .ifBlank { "无法连接或清理旧托管主机" }
                return Result.success(
                    deployedProbe.copy(
                        warningSummary = "新主机已部署运行，但旧主机清理失败（请手动停用旧主机守护进程）：$wipeErr",
                    ),
                )
            }
        }

        return Result.success(deployedProbe)
    }

    private suspend fun executeEnvironmentProbe(
        session: RemoteOperationSession,
    ): RemoteEnvProbeResult {
        val exec = session.exec(
            command = RemoteRestockDaemonScriptBuilder.buildEnvironmentProbeScript(),
            timeoutMillis = commandTimeoutMillis,
        )
        if (exec.exitCode != 0) {
            throw IllegalStateException(
                "远端环境探测失败（exit=${exec.exitCode}）：${exec.cleanTail}",
            )
        }
        return RemoteRestockDaemonScriptBuilder.parseEnvironmentProbeOutput(exec.output)
            ?: throw IllegalStateException("无法解析远端 VPS 环境探测结果：${exec.cleanTail}")
    }

    private suspend fun stageRemoteFiles(
        session: RemoteOperationSession,
        files: List<RemoteRestockDaemonScriptBuilder.StagedRemoteFile>,
        secretTokens: List<String> = emptyList(),
    ) {
        if (files.isEmpty()) return
        if (session.supportsSftp) {
            session.withSftp(timeoutMillis = commandTimeoutMillis) { client ->
                val remoteDir = resolveRemoteRestockDir(client.homeDirectory)
                files.forEach { file ->
                    client.uploadBytes(
                        remotePath = "$remoteDir/${file.fileName}",
                        bytes = file.payloadBytes,
                        overwrite = true,
                    )
                }
            }
        } else {
            val stageScript = RemoteRestockDaemonScriptBuilder.buildStageFilesViaPythonScript(files)
            val stageResult = session.exec(
                command = stageScript,
                timeoutMillis = stageTimeoutMillis,
            )
            if (stageResult.exitCode != 0) {
                throw IllegalStateException(
                    "通过终端安全写入远端文件失败（exit=${stageResult.exitCode}）：${stageResult.cleanTailRedacted(secretTokens)}",
                )
            }
        }
    }

    private fun decodeOptionalState(stateText: String?): RemoteDaemonStateDto? {
        if (stateText.isNullOrBlank()) return null
        return runCatching {
            json.decodeFromString<RemoteDaemonStateDto>(stateText)
        }.getOrNull()
    }

    private fun decodeFilteredEvents(
        eventsText: String?,
        afterEpochMillis: Long,
    ): List<RemoteRestockWaveEventDto> {
        if (eventsText.isNullOrBlank()) return emptyList()
        return eventsText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                runCatching {
                    json.decodeFromString<RemoteRestockWaveEventDto>(line)
                }.getOrNull()
            }
            .filter { it.detectedAtEpochMillis > afterEpochMillis }
            .sortedByDescending { it.detectedAtEpochMillis }
            .toList()
    }

    @Serializable
    private data class RemoteProbeUrlRequestPayload(
        val rawUrl: String,
        val customInStockKeyword: String = "",
        val customOutOfStockKeyword: String = "",
        val flareSolverr: RemoteFlareSolverrDto = RemoteFlareSolverrDto(),
    )

    @Serializable
    private data class RemoteProbeUrlResponsePayload(
        val rawUrl: String = "",
        val resolvedOrderUrl: String = "",
        val finalUrl: String = "",
        val httpStatusCode: Int = 0,
        val panelType: MerchantPanelType = MerchantPanelType.GENERIC,
        val stockStatus: RestockStockStatus = RestockStockStatus.UNKNOWN,
        val detectedTitle: String = "",
        val detectedPriceHint: String = "",
        val matchedSignal: String = "",
        val errorMessage: String? = null,
        val isTransientNetworkError: Boolean = false,
        val usedFlareSolverr: Boolean = false,
        val checkedAtEpochMillis: Long = 0L,
    ) {
        fun toDomain(
            fallbackRawUrl: String,
            fallbackClockMillis: Long,
        ): StockAnalysisResult = StockAnalysisResult(
            rawUrl = rawUrl.ifBlank { fallbackRawUrl },
            resolvedOrderUrl = resolvedOrderUrl.ifBlank { fallbackRawUrl },
            finalUrl = finalUrl.ifBlank { resolvedOrderUrl.ifBlank { fallbackRawUrl } },
            httpStatusCode = httpStatusCode,
            panelType = panelType,
            stockStatus = stockStatus,
            detectedTitle = detectedTitle,
            detectedPriceHint = detectedPriceHint,
            matchedSignal = matchedSignal,
            errorMessage = errorMessage,
            isTransientNetworkError = isTransientNetworkError,
            usedFlareSolverr = usedFlareSolverr,
            checkedAtEpochMillis = checkedAtEpochMillis.takeIf { it > 0L } ?: fallbackClockMillis,
        )
    }

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MILLIS: Long = RemoteHostSshExecutor.DEFAULT_COMMAND_TIMEOUT_MILLIS
        const val DEFAULT_STAGE_TIMEOUT_MILLIS: Long = 90_000L
        const val FLARESOLVERR_DEPLOY_TIMEOUT_MILLIS: Long = 180_000L
        private const val CLEANUP_SFTP_TIMEOUT_MILLIS: Long = 10_000L
        const val DEFAULT_MAX_HANDSHAKE_RETRIES: Int = RemoteHostSshExecutor.DEFAULT_MAX_HANDSHAKE_RETRIES
        const val DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS: Long = RemoteHostSshExecutor.DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS
        internal const val MAX_CAPTURED_OUTPUT_CHARS: Int = RemoteHostSshExecutor.MAX_CAPTURED_OUTPUT_CHARS

        internal fun collectConfigSecrets(config: RemoteDaemonConfigDto?): List<String> {
            if (config == null) return emptyList()
            return buildList {
                config.pushChannels.telegram.botToken.trim().takeIf { it.length >= 4 }?.let(::add)
                config.pushChannels.bark.deviceKey.trim().takeIf { it.length >= 4 }?.let(::add)
                config.pushChannels.webhook.secretValue.trim().takeIf { it.length >= 4 }?.let(::add)
                config.pushChannels.webhook.customHeaders.values.forEach { v ->
                    v.trim().takeIf { it.length >= 4 }?.let(::add)
                }
                addAll(RemoteHostSshExecutor.extractProxyCredentialTokens(config.flareSolverr.baseUrl))
            }
        }

        internal fun redactSecrets(
            raw: String,
            config: RemoteDaemonConfigDto? = null,
        ): String = RemoteHostSshExecutor.redactSecrets(
            raw = raw,
            extraSecrets = collectConfigSecrets(config),
        )

        internal fun isTransientHandshakeFailure(throwable: Throwable): Boolean =
            RemoteHostSshExecutor.isTransientHandshakeFailure(throwable)

        internal fun isDirectSshFallbackEligible(throwable: Throwable): Boolean =
            RemoteHostSshExecutor.isDirectSshFallbackEligible(throwable)

        internal fun translateFriendlySshError(
            throwable: Throwable,
            connectionMode: SshConnectionMode = SshConnectionMode.DIRECT_SSH,
        ): Throwable = RemoteHostSshExecutor.translateFriendlySshError(throwable, connectionMode)

        internal fun appendTailBounded(
            buffer: StringBuilder,
            chunk: String,
            maxChars: Int = MAX_CAPTURED_OUTPUT_CHARS,
        ) = RemoteHostSshExecutor.appendTailBounded(buffer, chunk, maxChars)

        internal fun resolveRemoteRestockDir(homeDirectory: String): String =
            RemoteHostSshExecutor.resolveRemoteBaseDir(
                homeDirectory = homeDirectory,
                baseDirRel = RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL,
            )
    }
}
