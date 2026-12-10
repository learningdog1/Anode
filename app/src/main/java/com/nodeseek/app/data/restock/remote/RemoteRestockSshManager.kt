package com.nodeseek.app.data.restock.remote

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
import com.nodeseek.app.domain.ssh.HostKeyVerificationResult
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshConnectionRequest
import com.nodeseek.app.domain.ssh.SshHostKeyMismatchException
import com.nodeseek.app.domain.ssh.SshJumpHostConnectionException
import com.nodeseek.app.domain.ssh.SshJumpHostCycleException
import com.nodeseek.app.domain.ssh.SshJumpHostResolver
import com.nodeseek.app.domain.ssh.SshMultiplexedSession
import com.nodeseek.app.domain.ssh.SshMultiplexedSessionTransport
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshSftpClient
import com.nodeseek.app.domain.ssh.SshSftpErrorCode
import com.nodeseek.app.domain.ssh.SshSftpException
import com.nodeseek.app.domain.ssh.SshSftpTransport
import com.nodeseek.app.domain.ssh.SshStreamEvent
import com.nodeseek.app.domain.ssh.SshTransport
import com.nodeseek.app.domain.ssh.SshVaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Production [RemoteRestockGateway] implementation orchestrating the cloud-hosted Python 3 restock
 * daemon (`anode_restockd.py`) over either:
 * - Direct SSH (`SshMultiplexedSessionTransport` for single-handshake channel multiplexing, with
 *   graceful fallback to `SshTransport` + `SshSftpTransport`), or
 * - Passwordless Probe Panel WebSocket Terminal (`ProbePanelTerminalTransport` for Nezha v1 & Komari)
 *   using SHA-256-verified GZIP + 76-column Base64 heredoc staging and single-roundtrip state reads.
 *
 * Reliability & security guarantees:
 * - Reuses ONE single authenticated SSH session (`openMultiplexedSession`) across multi-step
 *   `DIRECT_SSH` workflows (`deployOrUpgradeDaemon`, `pushConfigAndReload`, `pullStateAndEvents`,
 *   `sendRemoteTestPush`), eliminating back-to-back TCP handshakes that trigger `sshd` `MaxStartups`
 *   / OpenSSH 9.8+ `PerSourcePenalties` / `ufw limit ssh`.
 * - Combines staging and execution steps in `PANEL_TERMINAL` mode to minimize WebSocket opens.
 * - Retries transient pre-authentication TCP/SSH handshake failures once after [retryDelayMillis]
 *   (never retrying host-key mismatches, authentication failures, cancellations, or non-zero exits).
 * - Automatically falls back from blocked `DIRECT_SSH` (port 22) to `PANEL_TERMINAL` (HTTPS/WSS 443)
 *   on dual-capable hosts (`canDirectSsh && supportsPanelTerminalProtocol`).
 * - Translates raw JSch / socket errors into clear actionable Chinese diagnostics while preserving
 *   a brief raw detail.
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

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        prettyPrint = false
    }

    // Serializes concurrent remote operations targeting the same VPS (e.g. background health poll
    // vs. user-triggered probe-url / config push) so Panel Terminal WebSockets and sshd MaxStartups
    // never collide.
    private val serverMutexes = ConcurrentHashMap<String, Mutex>()

    private class AttemptHandshakeState {
        @Volatile
        var connectedOrExecuted: Boolean = false
    }

    private class AttemptExecutionException(
        val causeError: Throwable,
        val connectedOrExecuted: Boolean,
    ) : RuntimeException(causeError.message, causeError)

    private interface RemoteOperationSession {
        val supportsSftp: Boolean
        suspend fun exec(command: String, timeoutMillis: Long): SshExecOutcome
        suspend fun <T> withSftp(
            timeoutMillis: Long,
            block: suspend (SshSftpClient) -> T,
        ): T
    }

    override suspend fun probeEnvironment(serverId: String): Result<RemoteEnvProbeResult> =
        runGatewayCall {
            withRemoteSession(serverId = serverId) { session ->
                executeEnvironmentProbe(session)
            }
        }

    override suspend fun deployOrUpgradeDaemon(
        serverId: String,
        config: RemoteDaemonConfigDto,
        initialState: RemoteDaemonStateDto?,
    ): Result<RemoteEnvProbeResult> = runGatewayCall {
        withRemoteSession(serverId = serverId) { session ->
            val preProbe = executeEnvironmentProbe(session)
            if (!preProbe.python3Available) {
                val verHint = preProbe.pythonVersion.takeIf { it.isNotBlank() }?.let { "（当前版本 $it）" }.orEmpty()
                throw IllegalStateException("目标主机未安装 Python 3.8+$verHint，无法部署云端补货守护进程")
            }

            val needsScriptUpload =
                preProbe.installedScriptVersion != RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION

            // 1. In SFTP mode, ensure ~/.anode/restock exists with strict 0700 BEFORE SFTP uploads.
            //    In non-SFTP / PANEL_TERMINAL mode, buildStageFilesViaPythonScript already creates
            //    and chmods 0700, so skipping the separate prepare command saves a WebSocket open.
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

            // 2. Stage script (if missing/outdated), config.json, and optional state.json via SFTP
            //    (Direct SSH) or SHA-256-verified GZIP+Base64 heredoc (Probe Panel Terminal / no-SFTP).
            val normalizedConfig = config.normalized()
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
            // 3. Stage files and atomically promote (0700/0600), configure systemd/cron, start daemon & re-probe.
            //    In non-SFTP / PANEL_TERMINAL mode, combine staging + install into ONE WebSocket
            //    session (both start with `set -e`) so we halve panel terminal opens.
            val installScript = RemoteRestockDaemonScriptBuilder.buildInstallAndStartDaemonScript(
                promoteScriptTmp = needsScriptUpload,
                promoteConfigTmp = true,
                promoteStateTmp = stateBytes != null,
            )
            val installResult = if (session.supportsSftp) {
                stageRemoteFiles(session, filesToStage)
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
                    "部署或启动云端守护进程失败（exit=${installResult.exitCode}）：${installResult.cleanTail}",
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
        runGatewayCall {
            withRemoteSession(serverId = serverId) { session ->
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
    ): Result<Unit> = runGatewayCall {
        withRemoteSession(serverId = serverId) { session ->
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

            val configBytes = json.encodeToString(config.normalized()).toByteArray(StandardCharsets.UTF_8)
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
                stageRemoteFiles(session, filesToStage)
                val reloadResult = session.exec(
                    command = RemoteRestockDaemonScriptBuilder.buildPromoteConfigAndReloadScript(
                        promoteScriptTmp = needsScriptUpgrade,
                    ),
                    timeoutMillis = commandTimeoutMillis,
                )
                if (reloadResult.exitCode != 0) {
                    throw IllegalStateException(
                        "热更远端配置失败（exit=${reloadResult.exitCode}）：${reloadResult.cleanTail}",
                    )
                }
            } else {
                // Non-SFTP / PANEL_TERMINAL: combine staging + atomic promote & reload in ONE
                // terminal session (both scripts start with `set -e`, so staging errors abort promote).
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
                        "热更远端配置失败（exit=${combinedResult.exitCode}）：${combinedResult.cleanTail}",
                    )
                }
            }
        }
    }

    override suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long,
    ): Result<RemotePullResult> = runGatewayCall {
        withRemoteSession(serverId = serverId) { session ->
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
                    val stateText = readOptionalRemoteText(
                        client = client,
                        remotePath = "$remoteDir/${RemoteRestockDaemonScriptBuilder.REMOTE_STATE_NAME}",
                        tailIfLarger = false,
                    )
                    parsedState = decodeOptionalState(stateText)

                    val eventsText = readOptionalRemoteText(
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
    ): Result<StockAnalysisResult> = runGatewayCall {
        val normalizedFs = flareSolverr.normalized()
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
            // Budget covers direct fetch (15s) + loopback FlareSolverr lock wait (25s) +
            // FlareSolverr solve (maxTimeout) + HTTP read/SSH margin (30s).
            maxOf(commandTimeoutMillis, normalizedFs.maxTimeoutMillis.toLong() + 70_000L)
        } else {
            commandTimeoutMillis
        }

        withRemoteSession(serverId = serverId) { session ->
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
                    stageRemoteFiles(session, filesToStage)
                    session.exec(
                        command = RemoteRestockDaemonScriptBuilder.buildProbeUrlCommand(
                            base64Payload = b64Payload,
                            promoteScriptTmp = true,
                            stagedScriptTmpName = probeTmpName,
                        ),
                        timeoutMillis = effectiveTimeout,
                    )
                } else {
                    // Non-SFTP / PANEL_TERMINAL: install EXIT cleanup trap + stage to a per-call
                    // unique tmp filename + atomically promote (0600) + run --probe-url in ONE
                    // terminal session so concurrent pushConfigAndReload never collides.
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
                    "远端商品探测失败（exit=${exec.exitCode}）：${exec.cleanTail}",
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
    ): Result<Unit> = runGatewayCall {
        val normalized = config.normalized()
        if (!normalized.pushChannels.hasAnyConfiguredChannel) {
            throw IllegalArgumentException("请先启用并配置至少一个推送通道（Telegram / Bark / Webhook）")
        }

        val testConfigBytes = json.encodeToString(normalized).toByteArray(StandardCharsets.UTF_8)
        val testScriptTmpName =
            ".${RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.testpush.${UUID.randomUUID().toString().replace("-", "").take(12)}.tmp"

        withRemoteSession(serverId = serverId) { session ->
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
                stageRemoteFiles(session, filesToStage)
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
                // Non-SFTP / PANEL_TERMINAL: run dir prep + file staging + test push in ONE
                // single WebSocket session. Install EXIT cleanup trap before staging and switch
                // `set +e` before running `--test-push` so push errors still clean up temp files
                // and emit the structured __ANODE_RESTOCK_TEST_PUSH__ diagnostic marker.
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
                    ?: exec.cleanTail.takeIf { it != "无输出" }
                    ?: "远端未返回测试推送结果标记"
                throw IllegalStateException("远端测试推送失败：${redactSecrets(rawDetail, normalized)}")
            }
        }
    }

    override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = runGatewayCall {
        withRemoteSession(serverId = serverId) { session ->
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

        // 1. Best-effort pull latest state.json from the previous host (if reachable) so wave
        //    deduplication state (`alertWaveArmed`) carries over seamlessly.
        val carriedState: RemoteDaemonStateDto? = if (cleanFromId != null) {
            pullStateAndEvents(serverId = cleanFromId, afterEpochMillis = Long.MAX_VALUE)
                .getOrNull()
                ?.state
        } else {
            null
        }

        // 2. Deploy and start on the new host first. If this fails, do NOT disturb the old host!
        val deployResult = deployOrUpgradeDaemon(
            serverId = cleanToId,
            config = config,
            initialState = carriedState,
        )
        if (deployResult.isFailure) {
            return deployResult
        }

        // 3. New host is up and running: best-effort stop & wipe old host's daemon and credentials.
        //    Old-host wipe failure is non-fatal to migration, but surfaced as warningSummary so the
        //    user knows to check/stop the old VPS manually.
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

    private suspend fun <T> withRemoteSession(
        serverId: String,
        block: suspend (RemoteOperationSession) -> T,
    ): T {
        val lockKey = serverId.trim()
        val mutex = serverMutexes.computeIfAbsent(lockKey) { Mutex() }
        return mutex.withLock {
            val (profile, primaryRequest) = resolveRemoteTarget(serverId)
            try {
                runWithHandshakeRetry(
                    profile = profile,
                    request = primaryRequest,
                    block = block,
                )
            } catch (attemptEx: AttemptExecutionException) {
                val primaryError = attemptEx.causeError
                val canFallbackToPanel = primaryRequest.connectionMode == SshConnectionMode.DIRECT_SSH &&
                    !attemptEx.connectedOrExecuted &&
                    profile.canDirectSsh &&
                    profile.supportsPanelTerminalProtocol &&
                    panelTerminalTransport != null &&
                    isDirectSshFallbackEligible(primaryError)

                if (canFallbackToPanel) {
                    val panelRequest = SshJumpHostResolver.buildConnectionRequest(
                        vaultRepository = vaultRepository,
                        server = profile,
                        connectionModeOverride = SshConnectionMode.PANEL_TERMINAL,
                    )
                    try {
                        return@withLock runWithHandshakeRetry(
                            profile = profile,
                            request = panelRequest,
                            block = block,
                        )
                    } catch (fallbackAttemptEx: AttemptExecutionException) {
                        val fallbackError = fallbackAttemptEx.causeError
                        if (fallbackError is CancellationException && fallbackError !is TimeoutCancellationException) {
                            throw fallbackError
                        }
                        if (fallbackError is TimeoutCancellationException) {
                            currentCoroutineContext().ensureActive()
                        }
                        val translatedDirect = translateFriendlySshError(
                            throwable = primaryError,
                            connectionMode = SshConnectionMode.DIRECT_SSH,
                        )
                        val translatedFallback = translateFriendlySshError(
                            throwable = fallbackError,
                            connectionMode = SshConnectionMode.PANEL_TERMINAL,
                        )
                        val directMsg = translatedDirect.message?.trim().orEmpty()
                        val fallbackMsg = translatedFallback.message?.trim().orEmpty()
                        throw IOException(
                            "$directMsg；自动切换「探针终端」回退仍失败：$fallbackMsg",
                            fallbackError,
                        )
                    }
                }
                throw translateFriendlySshError(
                    throwable = primaryError,
                    connectionMode = primaryRequest.connectionMode,
                )
            }
        }
    }

    private suspend fun <T> runWithHandshakeRetry(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        block: suspend (RemoteOperationSession) -> T,
    ): T {
        val retries = maxHandshakeRetries.coerceAtLeast(0)
        var attempt = 0
        while (true) {
            val handshakeState = AttemptHandshakeState()
            try {
                return executeSingleAttempt(
                    profile = profile,
                    request = request,
                    handshakeState = handshakeState,
                    block = block,
                )
            } catch (t: Throwable) {
                if (t is CancellationException && t !is TimeoutCancellationException) {
                    throw t
                }
                if (t is TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                val canRetry = !handshakeState.connectedOrExecuted &&
                    attempt < retries &&
                    isTransientHandshakeFailure(t)
                if (canRetry) {
                    attempt++
                    if (retryDelayMillis > 0L) {
                        delay(retryDelayMillis)
                    }
                    continue
                }
                throw AttemptExecutionException(
                    causeError = t,
                    connectedOrExecuted = handshakeState.connectedOrExecuted,
                )
            }
        }
    }

    private suspend fun <T> executeSingleAttempt(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        handshakeState: AttemptHandshakeState,
        block: suspend (RemoteOperationSession) -> T,
    ): T {
        val isPanelTerminal = request.connectionMode == SshConnectionMode.PANEL_TERMINAL
        if (isPanelTerminal && panelTerminalTransport == null) {
            throw IllegalStateException(
                "当前主机「${profile.displayName}」使用探针终端免密连接，但探针终端传输通道尚未就绪，请检查探针面板配置或为该主机补充直连 SSH 凭据",
            )
        }

        val muxTransport = if (!isPanelTerminal) multiplexedTransport else null
        if (muxTransport != null) {
            val observedKeys = ArrayList<Pair<HostKeyVerificationResult, String?>>()
            val session = withTimeout(commandTimeoutMillis) {
                muxTransport.openMultiplexedSession(request = request) { verification, checkedServerId ->
                    observedKeys += verification to checkedServerId
                }
            }
            handshakeState.connectedOrExecuted = true
            try {
                for ((verification, checkedServerId) in observedKeys) {
                    persistObservedHostKey(
                        verification = verification,
                        serverId = checkedServerId ?: profile.id,
                    )
                }
                vaultRepository.markServerConnected(profile.id, clockMillis())
                return block(MultiplexedRemoteOperationSession(session))
            } finally {
                runCatching { session.close() }
            }
        }

        val legacySession = LegacyRemoteOperationSession(
            profile = profile,
            request = request,
            handshakeState = handshakeState,
        )
        return block(legacySession)
    }

    private inner class MultiplexedRemoteOperationSession(
        private val multiplexedSession: SshMultiplexedSession,
    ) : RemoteOperationSession {

        override val supportsSftp: Boolean = true

        override suspend fun exec(command: String, timeoutMillis: Long): SshExecOutcome =
            withTimeout(timeoutMillis) {
                val out = StringBuilder(2048)
                var exitCode: Int? = null
                multiplexedSession.executeCommand(command = command).collect { event ->
                    when (event) {
                        is SshStreamEvent.HostKeyObserved,
                        SshStreamEvent.Connected,
                        -> Unit
                        is SshStreamEvent.OutputChunk -> appendTailBounded(out, event.rawText)
                        is SshStreamEvent.Completed -> exitCode = event.exitCode
                    }
                }
                val resolvedExitCode = exitCode
                    ?: throw IOException("SSH 复用命令通道意外断开，未收到退出状态")
                SshExecOutcome(
                    output = out.toString(),
                    exitCode = resolvedExitCode,
                )
            }

        override suspend fun <T> withSftp(
            timeoutMillis: Long,
            block: suspend (SshSftpClient) -> T,
        ): T = withTimeout(timeoutMillis) {
            multiplexedSession.withSftpClient(block)
        }
    }

    private inner class LegacyRemoteOperationSession(
        private val profile: SshServerProfile,
        private val request: SshConnectionRequest,
        private val handshakeState: AttemptHandshakeState,
    ) : RemoteOperationSession {

        override val supportsSftp: Boolean =
            request.connectionMode == SshConnectionMode.DIRECT_SSH && sftpTransport != null

        override suspend fun exec(command: String, timeoutMillis: Long): SshExecOutcome =
            execCommandLegacy(
                profile = profile,
                request = request,
                command = command,
                timeoutMillis = timeoutMillis,
                handshakeState = handshakeState,
            )

        override suspend fun <T> withSftp(
            timeoutMillis: Long,
            block: suspend (SshSftpClient) -> T,
        ): T = withSftpClientLegacy(
            profile = profile,
            request = request,
            timeoutMillis = timeoutMillis,
            handshakeState = handshakeState,
            block = block,
        )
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

    private suspend fun resolveRemoteTarget(
        serverId: String,
    ): Pair<SshServerProfile, SshConnectionRequest> {
        val cleanId = serverId.trim()
        require(cleanId.isNotEmpty()) { "服务器 ID 不能为空" }
        vaultRepository.ensureLoaded()
        val profile = vaultRepository.serversFlow.value.firstOrNull { it.id == cleanId }
            ?: throw IllegalArgumentException("主机保险库中未找到指定的 VPS（ID: $cleanId）")
        if (!profile.canRemoteExecute) {
            val detail = if (profile.isProbeSynced) {
                "主机「${profile.displayName}」的探针协议不支持免密终端，且缺少直连 SSH 地址或密码/私钥凭据，请先在轻量 SSH 保险库中补全"
            } else {
                "主机「${profile.displayName}」缺少直连 SSH 地址或密码/私钥凭据，请先在轻量 SSH 保险库中补全"
            }
            throw IllegalStateException(detail)
        }
        val mode = profile.resolvedRemoteExecutionMode
        val request = SshJumpHostResolver.buildConnectionRequest(
            vaultRepository = vaultRepository,
            server = profile,
            connectionModeOverride = mode,
        )
        return profile to request
    }

    private suspend fun stageRemoteFiles(
        session: RemoteOperationSession,
        files: List<RemoteRestockDaemonScriptBuilder.StagedRemoteFile>,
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
                    "通过终端安全写入远端文件失败（exit=${stageResult.exitCode}）：${stageResult.cleanTail}",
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

    private suspend fun execCommandLegacy(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        command: String,
        timeoutMillis: Long,
        handshakeState: AttemptHandshakeState,
    ): SshExecOutcome {
        val isPanelTerminal = request.connectionMode == SshConnectionMode.PANEL_TERMINAL
        val transport = if (isPanelTerminal) {
            panelTerminalTransport
                ?: throw IllegalStateException(
                    "当前主机「${profile.displayName}」使用探针终端免密连接，但探针终端传输通道尚未就绪，请检查探针面板配置或为该主机补充直连 SSH 凭据",
                )
        } else {
            sshTransport
        }
        return withTimeout(timeoutMillis) {
            val out = StringBuilder(2048)
            var exitCode: Int? = null
            var connectedRecorded = false

            transport.execute(request = request, command = command).collect { event ->
                when (event) {
                    is SshStreamEvent.HostKeyObserved -> {
                        if (!isPanelTerminal) {
                            persistObservedHostKey(
                                verification = event.verification,
                                serverId = event.serverId ?: profile.id,
                            )
                        }
                    }
                    SshStreamEvent.Connected -> {
                        handshakeState.connectedOrExecuted = true
                        if (!connectedRecorded) {
                            connectedRecorded = true
                            vaultRepository.markServerConnected(profile.id, clockMillis())
                        }
                    }
                    is SshStreamEvent.OutputChunk -> {
                        handshakeState.connectedOrExecuted = true
                        appendTailBounded(out, event.rawText)
                    }
                    is SshStreamEvent.Completed -> {
                        handshakeState.connectedOrExecuted = true
                        exitCode = event.exitCode
                    }
                }
            }

            val resolvedExitCode = exitCode
                ?: throw IOException("远端命令通道意外断开，未收到退出状态")
            SshExecOutcome(
                output = out.toString(),
                exitCode = resolvedExitCode,
            )
        }
    }

    private suspend fun <T> withSftpClientLegacy(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        timeoutMillis: Long,
        handshakeState: AttemptHandshakeState,
        block: suspend (SshSftpClient) -> T,
    ): T {
        val transport = sftpTransport
            ?: throw IllegalStateException("当前 SSH 传输层不支持 SFTP 文件同步")
        val observedKeys = ArrayList<Pair<HostKeyVerificationResult, String?>>()
        val client = withTimeout(timeoutMillis) {
            transport.openSftpSession(request = request) { verification, checkedServerId ->
                observedKeys += verification to checkedServerId
            }
        }
        handshakeState.connectedOrExecuted = true
        try {
            for ((verification, checkedServerId) in observedKeys) {
                persistObservedHostKey(
                    verification = verification,
                    serverId = checkedServerId ?: profile.id,
                )
            }
            vaultRepository.markServerConnected(profile.id, clockMillis())
            return withTimeout(timeoutMillis) {
                block(client)
            }
        } finally {
            runCatching { client.close() }
        }
    }

    private suspend fun persistObservedHostKey(
        verification: HostKeyVerificationResult,
        serverId: String,
    ) {
        when (verification) {
            is HostKeyVerificationResult.FirstUseTrust,
            is HostKeyVerificationResult.KeyChangedWarning,
            -> vaultRepository.updateHostKeyFingerprint(
                serverId = serverId,
                fingerprintSha256 = verification.hostKey.fingerprintSha256,
                algorithm = verification.hostKey.algorithm,
            )
            is HostKeyVerificationResult.Trusted -> Unit
        }
    }

    private suspend fun readOptionalRemoteText(
        client: SshSftpClient,
        remotePath: String,
        tailIfLarger: Boolean,
    ): String? {
        return try {
            client.readTextPreview(
                remotePath = remotePath,
                maxBytes = MAX_REMOTE_STATE_BYTES,
                tailIfLarger = tailIfLarger,
            ).text
        } catch (sftpEx: SshSftpException) {
            if (sftpEx.code == SshSftpErrorCode.NOT_FOUND) {
                null
            } else {
                throw sftpEx
            }
        }
    }

    private suspend inline fun <T> runGatewayCall(crossinline block: suspend () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (tce: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(translateFriendlySshError(tce))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private data class SshExecOutcome(
        val output: String,
        val exitCode: Int,
    ) {
        val cleanTail: String
            get() = redactSecrets(
                RemoteRestockDaemonScriptBuilder.stripAnsi(output)
                    .replace("\r\n", "\n")
                    .trim()
                    .takeLast(280),
            ).ifBlank { "无输出" }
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
        const val DEFAULT_COMMAND_TIMEOUT_MILLIS: Long = 35_000L
        const val DEFAULT_STAGE_TIMEOUT_MILLIS: Long = 90_000L
        const val FLARESOLVERR_DEPLOY_TIMEOUT_MILLIS: Long = 180_000L
        private const val CLEANUP_SFTP_TIMEOUT_MILLIS: Long = 10_000L
        const val DEFAULT_MAX_HANDSHAKE_RETRIES: Int = 1
        const val DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS: Long = 1_200L
        private const val MAX_REMOTE_STATE_BYTES: Long = 1024L * 1024L
        internal const val MAX_CAPTURED_OUTPUT_CHARS: Int = 3 * 1024 * 1024
        private val CJK_CHAR_REGEX = Regex("""[\u4E00-\u9FFF]""")
        private val TG_BOT_TOKEN_URL_REGEX = Regex("""/bot\d+:[A-Za-z0-9_-]{8,}/""")
        private val PROXY_USERINFO_REGEX = Regex(""":[/]{2}[^/\s:@]+:[^/\s@]+@""")
        private val BEARER_TOKEN_REGEX = Regex("""(?i)\bBearer\s+\S+""")

        internal fun redactSecrets(
            raw: String,
            config: RemoteDaemonConfigDto? = null,
        ): String {
            if (raw.isEmpty()) return raw
            var sanitized = TG_BOT_TOKEN_URL_REGEX.replace(raw, "/bot[REDACTED]/")
            sanitized = PROXY_USERINFO_REGEX.replace(sanitized, "://[REDACTED]@")
            sanitized = BEARER_TOKEN_REGEX.replace(sanitized, "Bearer [REDACTED]")
            if (config != null) {
                val secrets = buildSet {
                    config.pushChannels.telegram.botToken.trim().takeIf { it.length >= 4 }?.let(::add)
                    config.pushChannels.bark.deviceKey.trim().takeIf { it.length >= 4 }?.let(::add)
                    config.pushChannels.webhook.secretValue.trim().takeIf { it.length >= 4 }?.let(::add)
                    config.pushChannels.webhook.customHeaders.values.forEach { v ->
                        v.trim().takeIf { it.length >= 4 }?.let(::add)
                    }
                }.sortedByDescending { it.length }
                for (secret in secrets) {
                    if (sanitized.contains(secret)) {
                        sanitized = sanitized.replace(secret, "[REDACTED]")
                    }
                }
            }
            return sanitized
        }

        private fun collectCauseChain(root: Throwable): List<Throwable> {
            val result = ArrayList<Throwable>(4)
            val seen = HashSet<Throwable>(4)
            var current: Throwable? = root
            var depth = 0
            while (current != null && depth < 8 && seen.add(current)) {
                result.add(current)
                current = current.cause
                depth++
            }
            return result
        }

        private fun isNonRetryableSecurityOrAuthError(throwable: Throwable): Boolean {
            val chain = collectCauseChain(throwable)
            if (chain.any {
                    it is SshHostKeyMismatchException ||
                        it is SshJumpHostCycleException ||
                        it is IllegalArgumentException ||
                        it is UnsupportedOperationException
                }
            ) {
                return true
            }
            if (throwable is CancellationException && throwable !is TimeoutCancellationException) {
                return true
            }
            val combined = chain.mapNotNull { it.message }.joinToString(" | ")
            return combined.contains("Auth fail", ignoreCase = true) ||
                combined.contains("Auth cancel", ignoreCase = true) ||
                combined.contains("USERAUTH fail", ignoreCase = true) ||
                combined.contains("authentication fail", ignoreCase = true) ||
                combined.contains("invalid privatekey", ignoreCase = true) ||
                combined.contains("SSH 认证失败") ||
                combined.contains("SSH 登录认证失败")
        }

        /**
         * Returns `true` ONLY for transient pre-authentication TCP/SSH handshake drops that are
         * safe to retry once (e.g. `SocketTimeoutException`, `"Read timed out"`,
         * `"connection is closed by foreign host"`, `"Connection reset"`, `"Broken pipe"`,
         * `"EOFException"`). Never matches host-key mismatches, auth failures, or cancellations.
         */
        internal fun isTransientHandshakeFailure(throwable: Throwable): Boolean {
            if (throwable is CancellationException) return false
            if (isNonRetryableSecurityOrAuthError(throwable)) return false
            val chain = collectCauseChain(throwable)
            if (chain.any { it is SocketTimeoutException || it is EOFException }) {
                return true
            }
            val combined = chain.mapNotNull { it.message }.joinToString(" | ")
            return combined.contains("Read timed out", ignoreCase = true) ||
                combined.contains("connect timed out", ignoreCase = true) ||
                combined.contains("connection is closed by foreign host", ignoreCase = true) ||
                combined.contains("Connection reset", ignoreCase = true) ||
                combined.contains("ECONNRESET", ignoreCase = true) ||
                combined.contains("Broken pipe", ignoreCase = true) ||
                combined.contains("connection abort", ignoreCase = true) ||
                combined.contains("ECONNABORTED", ignoreCase = true) ||
                combined.contains("EOFException", ignoreCase = true) ||
                combined.contains("End of IO Stream Read", ignoreCase = true) ||
                (combined.contains("Session.connect", ignoreCase = true) &&
                    (combined.contains("timed out", ignoreCase = true) ||
                        combined.contains("timeout", ignoreCase = true) ||
                        combined.contains("closed", ignoreCase = true) ||
                        combined.contains("reset", ignoreCase = true)))
        }

        /**
         * Returns `true` when a `DIRECT_SSH` pre-connect / handshake failure indicates port 22 or
         * the TCP tunnel is blocked/unreachable and automatic fallback to `PANEL_TERMINAL`
         * (HTTPS/WSS 443) is safe. Never falls back on host-key mismatches or auth failures.
         */
        internal fun isDirectSshFallbackEligible(throwable: Throwable): Boolean {
            if (throwable is CancellationException && throwable !is TimeoutCancellationException) {
                return false
            }
            if (isNonRetryableSecurityOrAuthError(throwable)) return false
            if (throwable is TimeoutCancellationException) return true
            if (isTransientHandshakeFailure(throwable)) return true

            val chain = collectCauseChain(throwable)
            if (chain.any {
                    it is ConnectException ||
                        it is NoRouteToHostException ||
                        it is PortUnreachableException ||
                        it is SocketException
                }
            ) {
                return true
            }
            val combined = chain.mapNotNull { it.message }.joinToString(" | ")
            return combined.contains("Connection refused", ignoreCase = true) ||
                combined.contains("ECONNREFUSED", ignoreCase = true) ||
                combined.contains("No route to host", ignoreCase = true) ||
                combined.contains("Network is unreachable", ignoreCase = true) ||
                combined.contains("Host is unreachable", ignoreCase = true) ||
                combined.contains("ENETUNREACH", ignoreCase = true) ||
                combined.contains("EHOSTUNREACH", ignoreCase = true)
        }

        /**
         * Translates raw JSch / JVM socket exceptions into clear, actionable Chinese diagnostics
         * while preserving a concise raw error tail. Domain exceptions (e.g.
         * [SshHostKeyMismatchException], [SshJumpHostConnectionException], already-localized errors)
         * are returned unchanged.
         */
        internal fun translateFriendlySshError(
            throwable: Throwable,
            connectionMode: SshConnectionMode = SshConnectionMode.DIRECT_SSH,
        ): Throwable {
            if (throwable is CancellationException && throwable !is TimeoutCancellationException) {
                return throwable
            }
            if (throwable is SshHostKeyMismatchException ||
                throwable is SshJumpHostConnectionException ||
                throwable is SshJumpHostCycleException ||
                throwable is SshSftpException ||
                throwable is IllegalArgumentException
            ) {
                return throwable
            }

            val topMessage = throwable.message?.trim().orEmpty()
            val chain = collectCauseChain(throwable)
            val combined = chain.mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
                .joinToString(" | ")
            val hasRawTransportPrefix = combined.contains("Session.connect", ignoreCase = true) ||
                combined.contains("JSchException", ignoreCase = true) ||
                combined.contains("SocketTimeoutException", ignoreCase = true) ||
                combined.contains("connection is closed by foreign host", ignoreCase = true)

            if (throwable is IllegalStateException &&
                CJK_CHAR_REGEX.containsMatchIn(topMessage) &&
                !hasRawTransportPrefix
            ) {
                return throwable
            }

            val briefRaw = topMessage
                .ifBlank { throwable.javaClass.simpleName }
                .replace(Regex("""\s+"""), " ")
                .take(120)

            val isPanel = connectionMode == SshConnectionMode.PANEL_TERMINAL
            val friendlyPrefix = when {
                !isPanel && (
                    combined.contains("Auth fail", ignoreCase = true) ||
                        combined.contains("Auth cancel", ignoreCase = true) ||
                        combined.contains("USERAUTH fail", ignoreCase = true) ||
                        combined.contains("authentication fail", ignoreCase = true)
                    ) ->
                    "SSH 登录认证失败，请在轻量 SSH 保险库核对用户名、密码或私钥"

                !isPanel && (
                    combined.contains("invalid privatekey", ignoreCase = true) ||
                        combined.contains("failed to decrypt", ignoreCase = true)
                    ) ->
                    "SSH 私钥格式无效或私钥口令错误，请在轻量 SSH 保险库核对私钥配置"

                combined.contains("connection is closed by foreign host", ignoreCase = true) ->
                    if (isPanel) {
                        "探针终端连接被远端中断，请检查探针面板与节点在线状态后重试"
                    } else {
                        "SSH 握手被远端中断（可能触发了服务器 sshd 并发/防爆破限制，或手机 VPN 代理节点拦截了 22 端口；建议将 VPS IP 加入 VPN 直连规则或切换为「探针终端」）"
                    }

                chain.any { it is SocketTimeoutException } ||
                    throwable is TimeoutCancellationException ||
                    combined.contains("Read timed out", ignoreCase = true) ||
                    combined.contains("connect timed out", ignoreCase = true) ||
                    combined.contains("SocketTimeoutException", ignoreCase = true) ||
                    (combined.contains("Session.connect", ignoreCase = true) &&
                        (combined.contains("timed out", ignoreCase = true) ||
                            combined.contains("timeout", ignoreCase = true))) ->
                    if (isPanel) {
                        "探针终端连接超时，请检查探针面板与目标节点网络连通性后重试"
                    } else {
                        "SSH 连接握手超时（请检查服务器端口连通性；若开启了手机 VPN 建议将 VPS IP 设为直连，或切换为「探针终端」）"
                    }

                chain.any { it is ConnectException } ||
                    combined.contains("Connection refused", ignoreCase = true) ||
                    combined.contains("ECONNREFUSED", ignoreCase = true) ->
                    if (isPanel) {
                        "探针面板连接被拒绝，请确认面板服务在线"
                    } else {
                        "SSH 连接被拒绝，请确认服务器 SSH 端口是否正确且 sshd 服务在线"
                    }

                chain.any { it is EOFException } ||
                    combined.contains("Connection reset", ignoreCase = true) ||
                    combined.contains("ECONNRESET", ignoreCase = true) ||
                    combined.contains("Broken pipe", ignoreCase = true) ||
                    combined.contains("connection abort", ignoreCase = true) ||
                    combined.contains("ECONNABORTED", ignoreCase = true) ||
                    combined.contains("EOFException", ignoreCase = true) ||
                    combined.contains("End of IO Stream Read", ignoreCase = true) ->
                    if (isPanel) {
                        "探针终端连接被重置或中断，请稍后重试或检查探针面板状态"
                    } else {
                        "SSH 握手连接被重置或中断（可能受网络波动、服务器 sshd 并发限制或手机 VPN 22 端口代理影响；建议将 VPS IP 设为 VPN 直连或切换为「探针终端」）"
                    }

                chain.any { it is UnknownHostException } ||
                    combined.contains("UnknownHostException", ignoreCase = true) ||
                    combined.contains("Unable to resolve host", ignoreCase = true) ->
                    "无法解析服务器域名，请检查主机地址拼写或 DNS 设置"

                chain.any { it is NoRouteToHostException || it is PortUnreachableException } ||
                    combined.contains("No route to host", ignoreCase = true) ||
                    combined.contains("Network is unreachable", ignoreCase = true) ||
                    combined.contains("Host is unreachable", ignoreCase = true) ->
                    "无法连接至目标服务器网络，请检查网络状态或手机 VPN 分流规则"

                else -> null
            } ?: return throwable

            return IOException("$friendlyPrefix（原始错误：$briefRaw）", throwable)
        }

        internal fun appendTailBounded(
            buffer: StringBuilder,
            chunk: String,
            maxChars: Int = MAX_CAPTURED_OUTPUT_CHARS,
        ) {
            if (chunk.isEmpty() || maxChars <= 0) return
            if (chunk.length >= maxChars) {
                buffer.setLength(0)
                buffer.append(chunk, chunk.length - maxChars, chunk.length)
                return
            }
            val overflow = buffer.length + chunk.length - maxChars
            if (overflow > 0) {
                buffer.delete(0, overflow)
            }
            buffer.append(chunk)
        }

        internal fun resolveRemoteRestockDir(homeDirectory: String): String {
            val cleanHome = homeDirectory.trim().trimEnd('/')
            return if (cleanHome.isEmpty()) {
                "/${RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL}"
            } else {
                "$cleanHome/${RemoteRestockDaemonScriptBuilder.REMOTE_BASE_DIR_REL}"
            }
        }
    }
}
