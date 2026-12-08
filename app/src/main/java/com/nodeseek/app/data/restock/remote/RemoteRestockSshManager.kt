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
import com.nodeseek.app.domain.ssh.SshJumpHostResolver
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshSftpClient
import com.nodeseek.app.domain.ssh.SshSftpErrorCode
import com.nodeseek.app.domain.ssh.SshSftpException
import com.nodeseek.app.domain.ssh.SshSftpTransport
import com.nodeseek.app.domain.ssh.SshStreamEvent
import com.nodeseek.app.domain.ssh.SshTransport
import com.nodeseek.app.domain.ssh.SshVaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Production [RemoteRestockGateway] implementation orchestrating the cloud-hosted Python 3 restock
 * daemon (`anode_restockd.py`) over either:
 * - Direct SSH (`SshTransport` + `SshSftpTransport`), or
 * - Passwordless Probe Panel WebSocket Terminal (`ProbePanelTerminalTransport` for Nezha v1 & Komari)
 *   using SHA-256-verified GZIP + 76-column Base64 heredoc staging and single-roundtrip state reads.
 *
 * Responsibilities:
 * - Validates [SshServerProfile.canRemoteExecute] and resolves connection mode / ProxyJump /
 *   decrypted credentials via [SshJumpHostResolver].
 * - Enforces TOFU host key persistence (`updateHostKeyFingerprint`) on Direct SSH sessions and
 *   updates `lastConnected` timestamps (`markServerConnected`) on both Direct SSH and Panel Terminal.
 * - Uploads `anode_restockd.py`, `config.json`, and optional `state.json` atomically through
 *   staging temp files inside a `0700` directory followed by `chmod 0600/0700` + `mv -f`.
 * - Automatically upgrades `anode_restockd.py` whenever remote `installedScriptVersion !=
 *   RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION`.
 * - Supports safe host migration (`pull state -> deploy target -> wipe old host`) across any
 *   combination of Direct SSH and Probe Panel Terminal hosts without harming the old host if
 *   target deployment fails.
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
) : RemoteRestockGateway {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        prettyPrint = false
    }

    override suspend fun probeEnvironment(serverId: String): Result<RemoteEnvProbeResult> =
        runGatewayCall {
            val (profile, request) = resolveRemoteTarget(serverId)
            executeEnvironmentProbe(profile, request)
        }

    override suspend fun deployOrUpgradeDaemon(
        serverId: String,
        config: RemoteDaemonConfigDto,
        initialState: RemoteDaemonStateDto?,
    ): Result<RemoteEnvProbeResult> = runGatewayCall {
        val (profile, request) = resolveRemoteTarget(serverId)
        val preProbe = executeEnvironmentProbe(profile, request)
        if (!preProbe.python3Available) {
            val verHint = preProbe.pythonVersion.takeIf { it.isNotBlank() }?.let { "（当前版本 $it）" }.orEmpty()
            throw IllegalStateException("目标主机未安装 Python 3.8+$verHint，无法部署云端补货守护进程")
        }

        val needsScriptUpload =
            preProbe.installedScriptVersion != RemoteRestockDaemonScriptBuilder.CURRENT_SCRIPT_VERSION

        // 1. Ensure ~/.anode/restock exists with strict 0700 BEFORE uploading any credentials.
        val prepResult = execCommand(
            profile = profile,
            request = request,
            command = RemoteRestockDaemonScriptBuilder.buildPrepareDirectoryScript(),
            timeoutMillis = commandTimeoutMillis,
        )
        if (prepResult.exitCode != 0) {
            throw IllegalStateException(
                "初始化远端目录 ~/.anode/restock 失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
            )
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
        stageRemoteFiles(profile, request, filesToStage)

        // 3. Atomically promote staged files (0700/0600), configure systemd/cron, start daemon & re-probe.
        val installResult = execCommand(
            profile = profile,
            request = request,
            command = RemoteRestockDaemonScriptBuilder.buildInstallAndStartDaemonScript(
                promoteScriptTmp = needsScriptUpload,
                promoteConfigTmp = true,
                promoteStateTmp = stateBytes != null,
            ),
            timeoutMillis = commandTimeoutMillis,
        )
        if (installResult.exitCode != 0) {
            throw IllegalStateException(
                "部署或启动云端守护进程失败（exit=${installResult.exitCode}）：${installResult.cleanTail}",
            )
        }

        RemoteRestockDaemonScriptBuilder.parseEnvironmentProbeOutput(installResult.output)
            ?: executeEnvironmentProbe(profile, request)
    }

    override suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit> =
        runGatewayCall {
            val (profile, request) = resolveRemoteTarget(serverId)
            val exec = execCommand(
                profile = profile,
                request = request,
                command = RemoteRestockDaemonScriptBuilder.buildDeployLoopbackFlareSolverrScript(),
                timeoutMillis = flareSolverrDeployTimeoutMillis,
            )
            if (exec.exitCode != 0) {
                throw IllegalStateException(
                    "部署本机回环 FlareSolverr 失败（exit=${exec.exitCode}）：${exec.cleanTail}",
                )
            }
        }

    override suspend fun pushConfigAndReload(
        serverId: String,
        config: RemoteDaemonConfigDto,
    ): Result<Unit> = runGatewayCall {
        val (profile, request) = resolveRemoteTarget(serverId)
        val prepResult = execCommand(
            profile = profile,
            request = request,
            command = RemoteRestockDaemonScriptBuilder.buildPrepareDirectoryScript(),
            timeoutMillis = commandTimeoutMillis,
        )
        if (prepResult.exitCode != 0) {
            throw IllegalStateException(
                "准备远端配置目录失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
            )
        }

        val detectedVersion = RemoteRestockDaemonScriptBuilder.parsePrepareScriptVersion(prepResult.output)
        val needsScriptUpgrade = detectedVersion != null &&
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
        stageRemoteFiles(profile, request, filesToStage)

        val reloadResult = execCommand(
            profile = profile,
            request = request,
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
    }

    override suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long,
    ): Result<RemotePullResult> = runGatewayCall {
        val (profile, request) = resolveRemoteTarget(serverId)
        val useSftp = shouldUseSftp(request)
        val statusExec = execCommand(
            profile = profile,
            request = request,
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
            withSftpClient(profile, request) { client ->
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
        )
    }

    override suspend fun probeUrlViaRemote(
        serverId: String,
        rawUrl: String,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
        flareSolverr: RemoteFlareSolverrDto,
    ): Result<StockAnalysisResult> = runGatewayCall {
        val (profile, request) = resolveRemoteTarget(serverId)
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
            maxOf(commandTimeoutMillis, normalizedFs.maxTimeoutMillis.toLong() + 25_000L)
        } else {
            commandTimeoutMillis
        }

        val exec = execCommand(
            profile = profile,
            request = request,
            command = RemoteRestockDaemonScriptBuilder.buildProbeUrlCommand(b64Payload),
            timeoutMillis = effectiveTimeout,
        )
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

    override suspend fun sendRemoteTestPush(
        serverId: String,
        config: RemoteDaemonConfigDto,
    ): Result<Unit> = runGatewayCall {
        val normalized = config.normalized()
        if (!normalized.pushChannels.hasAnyConfiguredChannel) {
            throw IllegalArgumentException("请先启用并配置至少一个推送通道（Telegram / Bark / Webhook）")
        }
        val (profile, request) = resolveRemoteTarget(serverId)

        val prepResult = execCommand(
            profile = profile,
            request = request,
            command = RemoteRestockDaemonScriptBuilder.buildPrepareDirectoryScript(),
            timeoutMillis = commandTimeoutMillis,
        )
        if (prepResult.exitCode != 0) {
            throw IllegalStateException(
                "初始化远端测试环境失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
            )
        }

        val scriptBytes = RemoteRestockDaemonScriptBuilder.buildPythonDaemonScript()
            .toByteArray(StandardCharsets.UTF_8)
        val testConfigBytes = json.encodeToString(normalized).toByteArray(StandardCharsets.UTF_8)

        stageRemoteFiles(
            profile = profile,
            request = request,
            files = listOf(
                RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                    fileName = ".${RemoteRestockDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.tmp",
                    payloadBytes = scriptBytes,
                    modeOctal = "600",
                ),
                RemoteRestockDaemonScriptBuilder.StagedRemoteFile(
                    fileName = RemoteRestockDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME,
                    payloadBytes = testConfigBytes,
                    modeOctal = "600",
                ),
            ),
        )

        val exec = execCommand(
            profile = profile,
            request = request,
            command = RemoteRestockDaemonScriptBuilder.buildTestPushCommand(
                promoteScriptTmp = true,
                useTempConfig = true,
            ),
            timeoutMillis = commandTimeoutMillis,
        )
        val parsed = RemoteRestockDaemonScriptBuilder.parseTestPushOutput(exec.output)
        if (exec.exitCode != 0 || parsed?.first == false) {
            val detail = parsed?.second?.takeIf { it.isNotBlank() } ?: exec.cleanTail
            throw IllegalStateException("远端测试推送失败：$detail")
        }
    }

    override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = runGatewayCall {
        val (profile, request) = resolveRemoteTarget(serverId)
        val exec = execCommand(
            profile = profile,
            request = request,
            command = RemoteRestockDaemonScriptBuilder.buildUninstallAndWipeScript(),
            timeoutMillis = commandTimeoutMillis,
        )
        if (exec.exitCode != 0) {
            throw IllegalStateException(
                "卸载并擦除远端守护文件失败（exit=${exec.exitCode}）：${exec.cleanTail}",
            )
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
        if (cleanFromId != null) {
            uninstallAndWipe(cleanFromId)
        }

        return deployResult
    }

    private suspend fun executeEnvironmentProbe(
        profile: SshServerProfile,
        request: SshConnectionRequest,
    ): RemoteEnvProbeResult {
        val exec = execCommand(
            profile = profile,
            request = request,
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

    private fun shouldUseSftp(request: SshConnectionRequest): Boolean =
        request.connectionMode == SshConnectionMode.DIRECT_SSH && sftpTransport != null

    private suspend fun stageRemoteFiles(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        files: List<RemoteRestockDaemonScriptBuilder.StagedRemoteFile>,
    ) {
        if (files.isEmpty()) return
        if (shouldUseSftp(request)) {
            withSftpClient(profile, request) { client ->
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
            val stageResult = execCommand(
                profile = profile,
                request = request,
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

    private suspend fun execCommand(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        command: String,
        timeoutMillis: Long,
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
                        if (!connectedRecorded) {
                            connectedRecorded = true
                            vaultRepository.markServerConnected(profile.id, clockMillis())
                        }
                    }
                    is SshStreamEvent.OutputChunk -> {
                        appendTailBounded(out, event.rawText)
                    }
                    is SshStreamEvent.Completed -> {
                        exitCode = event.exitCode
                    }
                }
            }

            SshExecOutcome(
                output = out.toString(),
                exitCode = exitCode ?: 0,
            )
        }
    }

    private suspend fun <T> withSftpClient(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        block: suspend (SshSftpClient) -> T,
    ): T {
        val transport = sftpTransport
            ?: throw IllegalStateException("当前 SSH 传输层不支持 SFTP 文件同步")
        val observedKeys = ArrayList<Pair<HostKeyVerificationResult, String?>>()
        val client = withTimeout(commandTimeoutMillis) {
            transport.openSftpSession(request = request) { verification, checkedServerId ->
                observedKeys += verification to checkedServerId
            }
        }
        try {
            for ((verification, checkedServerId) in observedKeys) {
                persistObservedHostKey(
                    verification = verification,
                    serverId = checkedServerId ?: profile.id,
                )
            }
            vaultRepository.markServerConnected(profile.id, clockMillis())
            return withTimeout(commandTimeoutMillis) {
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
            Result.failure(tce)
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
            get() = RemoteRestockDaemonScriptBuilder.stripAnsi(output)
                .replace("\r\n", "\n")
                .trim()
                .takeLast(280)
                .ifBlank { "无输出" }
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
        private const val MAX_REMOTE_STATE_BYTES: Long = 1024L * 1024L
        internal const val MAX_CAPTURED_OUTPUT_CHARS: Int = 3 * 1024 * 1024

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
