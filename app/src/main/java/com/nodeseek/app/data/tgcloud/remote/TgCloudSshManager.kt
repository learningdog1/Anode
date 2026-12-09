package com.nodeseek.app.data.tgcloud.remote

import androidx.compose.runtime.Immutable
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
import com.nodeseek.app.domain.tgcloud.TgCloudEnvProbe
import com.nodeseek.app.domain.tgcloud.TgCloudHitEvent
import com.nodeseek.app.domain.tgcloud.TgCloudKeywordRulePayload
import com.nodeseek.app.domain.tgcloud.TgCloudNodeSeekAuthPayload
import com.nodeseek.app.domain.tgcloud.TgCloudOverseasFilterPayload
import com.nodeseek.app.domain.tgcloud.TgCloudProbePanelPayload
import com.nodeseek.app.domain.tgcloud.TgCloudRenewalTargetPayload
import com.nodeseek.app.domain.tgcloud.TgCloudSeekMailOtpPayload
import com.nodeseek.app.domain.tgcloud.TgCloudWatermarksSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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

@Immutable
@Serializable
data class TgCloudRemoteTelegramPushDto(
    val enabled: Boolean = false,
    val botToken: String = "",
    val chatId: String = "",
    val messageThreadId: Long? = null,
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    val disableNotification: Boolean = false,
    val botUsername: String = "",
) {
    val isConfigured: Boolean
        get() = enabled && botToken.trim().isNotEmpty() && chatId.trim().isNotEmpty()

    companion object {
        const val DEFAULT_API_BASE_URL: String = "https://api.telegram.org"
    }
}

@Immutable
@Serializable
data class TgCloudRemoteBarkPushDto(
    val enabled: Boolean = false,
    val serverUrl: String = DEFAULT_SERVER_URL,
    val deviceKey: String = "",
    val sound: String = "",
    val group: String = "Anode",
    val isArchive: Boolean = true,
) {
    val isConfigured: Boolean
        get() = enabled && serverUrl.trim().isNotEmpty() && deviceKey.trim().isNotEmpty()

    companion object {
        const val DEFAULT_SERVER_URL: String = "https://api.day.app"
    }
}

@Immutable
@Serializable
data class TgCloudRemoteWebhookPushDto(
    val enabled: Boolean = false,
    val url: String = "",
    val secretHeaderName: String = DEFAULT_SECRET_HEADER_NAME,
    val secretValue: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
) {
    val isConfigured: Boolean
        get() = enabled && url.trim().isNotEmpty()

    companion object {
        const val DEFAULT_SECRET_HEADER_NAME: String = "X-Anode-Secret"
    }
}

@Immutable
@Serializable
data class TgCloudRemotePushChannelsDto(
    val telegram: TgCloudRemoteTelegramPushDto = TgCloudRemoteTelegramPushDto(),
    val bark: TgCloudRemoteBarkPushDto = TgCloudRemoteBarkPushDto(),
    val webhook: TgCloudRemoteWebhookPushDto = TgCloudRemoteWebhookPushDto(),
) {
    val hasAnyConfiguredChannel: Boolean
        get() = telegram.isConfigured || bark.isConfigured || webhook.isConfigured
}

/**
 * Complete sanitized wire configuration document written atomically (`0600`) to
 * `~/.anode/tg_monitor/config.json` on the remote VPS.
 */
@Immutable
@Serializable
data class TgCloudRemoteConfigDto(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val serverAlias: String = "",
    val pollingTier: String = "standard",
    val interactiveStatusCommandEnabled: Boolean = true,
    val outboundProxyUrl: String = "",
    val selectedTelegramTypes: List<String> = emptyList(),
    val pushChannels: TgCloudRemotePushChannelsDto = TgCloudRemotePushChannelsDto(),
    val nodeSeekAuth: TgCloudNodeSeekAuthPayload = TgCloudNodeSeekAuthPayload(),
    val keywordRules: List<TgCloudKeywordRulePayload> = emptyList(),
    val trackedTopics: List<TgCloudTrackedTopicPayloadWire> = emptyList(),
    val probePanels: List<TgCloudProbePanelPayload> = emptyList(),
    val renewalTargets: List<TgCloudRenewalTargetPayload> = emptyList(),
    val overseasFilterConfig: TgCloudOverseasFilterPayload = TgCloudOverseasFilterPayload(),
    val seekMailOtpConfig: TgCloudSeekMailOtpPayload = TgCloudSeekMailOtpPayload(),
    val initialWatermarks: TgCloudWatermarksSnapshot = TgCloudWatermarksSnapshot(),
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}

@Immutable
@Serializable
data class TgCloudTrackedTopicPayloadWire(
    val topicId: Long,
    val title: String = "",
    val categoryName: String = "",
    val lastKnownFloor: Int = -1,
    val isActive: Boolean = true,
)

@Immutable
@Serializable
data class TgCloudRemoteModuleStateDto(
    val moduleId: String = "",
    val status: String = "DISABLED",
    val lastCheckedEpochMillis: Long = 0L,
    val lastHitEpochMillis: Long = 0L,
    val totalHitsCount: Long = 0L,
    val totalChecksCount: Long = 0L,
    val consecutiveErrors: Int = 0,
    val lastErrorMessage: String? = null,
)

@Immutable
@Serializable
data class TgCloudRemoteStateDto(
    val scriptVersion: Int = 1,
    val daemonPid: Long? = null,
    val startedAtEpochMillis: Long = 0L,
    val lastHeartbeatEpochMillis: Long = 0L,
    val statusCommandConflictDisabled: Boolean = false,
    val modules: Map<String, TgCloudRemoteModuleStateDto> = emptyMap(),
    val watermarks: TgCloudWatermarksSnapshot = TgCloudWatermarksSnapshot(),
)

@Immutable
data class TgCloudPullResult(
    val daemonRunning: Boolean,
    val keepAliveModeLabel: String,
    val state: TgCloudRemoteStateDto? = null,
    val rawStateJson: String? = null,
    val events: List<TgCloudHitEvent> = emptyList(),
    val installedScriptVersion: Int? = null,
)

/**
 * Low-level remote transport gateway managing `~/.anode/tg_monitor/anode_tg_monitord.py` over
 * Direct SSH (with multiplexed sessions + SFTP) or passwordless Nezha v1 / Komari WebSocket terminal.
 */
interface TgCloudGateway {
    suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe>

    suspend fun deployOrUpgradeDaemon(
        serverId: String,
        config: TgCloudRemoteConfigDto,
        initialStateJson: String? = null,
    ): Result<TgCloudEnvProbe>

    suspend fun pushConfigAndReload(
        serverId: String,
        config: TgCloudRemoteConfigDto,
    ): Result<Unit>

    suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long = 0L,
    ): Result<TgCloudPullResult>

    suspend fun sendRemoteTestPush(
        serverId: String,
        config: TgCloudRemoteConfigDto,
    ): Result<Unit>

    suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        config: TgCloudRemoteConfigDto,
    ): Result<TgCloudEnvProbe>

    suspend fun uninstallAndWipe(serverId: String): Result<Unit>
}

/**
 * Production [TgCloudGateway] implementation supporting both Direct SSH (multiplexed session + SFTP)
 * and Nezha v1 / Komari Probe Panel WebSocket Terminal (`PANEL_TERMINAL`) with automatic
 * port-22-blocked fallback to `PANEL_TERMINAL`, single pre-auth handshake retry, TOFU host-key
 * persistence, and atomic `0700`/`0600` GZIP+Base64 SHA-256 staging under `~/.anode/tg_monitor/`.
 */
class TgCloudSshManager(
    private val vaultRepository: SshVaultRepository,
    private val sshTransport: SshTransport,
    private val sftpTransport: SshSftpTransport? = sshTransport as? SshSftpTransport,
    private val panelTerminalTransport: SshTransport? = null,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val commandTimeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MILLIS,
    private val stageTimeoutMillis: Long = maxOf(commandTimeoutMillis, DEFAULT_STAGE_TIMEOUT_MILLIS),
    private val multiplexedTransport: SshMultiplexedSessionTransport? =
        sshTransport as? SshMultiplexedSessionTransport,
    private val maxHandshakeRetries: Int = DEFAULT_MAX_HANDSHAKE_RETRIES,
    private val retryDelayMillis: Long = DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS,
) : TgCloudGateway {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        prettyPrint = false
    }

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
        val transportLabel: String
        suspend fun exec(command: String, timeoutMillis: Long): SshExecOutcome
        suspend fun <T> withSftp(
            timeoutMillis: Long,
            block: suspend (SshSftpClient) -> T,
        ): T
    }

    override suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe> =
        runGatewayCall {
            withRemoteSession(serverId = serverId) { session ->
                executeEnvironmentProbe(session)
            }
        }

    override suspend fun deployOrUpgradeDaemon(
        serverId: String,
        config: TgCloudRemoteConfigDto,
        initialStateJson: String?,
    ): Result<TgCloudEnvProbe> = runGatewayCall {
        withRemoteSession(serverId = serverId) { session ->
            val preProbe = executeEnvironmentProbe(session)
            if (!preProbe.python3Available) {
                val verHint = preProbe.pythonVersion.takeIf { it.isNotBlank() }?.let { "（当前版本 $it）" }.orEmpty()
                throw IllegalStateException("目标主机未安装 Python 3.8+$verHint，无法部署 Telegram 云端监控守护进程")
            }

            val needsScriptUpload =
                preProbe.installedScriptVersion != TgCloudDaemonScriptBuilder.CURRENT_SCRIPT_VERSION

            if (session.supportsSftp) {
                val prepResult = session.exec(
                    command = TgCloudDaemonScriptBuilder.buildPrepareDirectoryScript(),
                    timeoutMillis = commandTimeoutMillis,
                )
                if (prepResult.exitCode != 0) {
                    throw IllegalStateException(
                        "初始化远端目录 ~/.anode/tg_monitor 失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
                    )
                }
            }

            val configBytes = json.encodeToString(config).toByteArray(StandardCharsets.UTF_8)
            val stateBytes = initialStateJson?.trim()?.takeIf { it.startsWith("{") && it.endsWith("}") }
                ?.toByteArray(StandardCharsets.UTF_8)
            val scriptBytes = if (needsScriptUpload) {
                TgCloudDaemonScriptBuilder.buildPythonDaemonScript().toByteArray(StandardCharsets.UTF_8)
            } else {
                null
            }

            val filesToStage = buildList {
                if (scriptBytes != null) {
                    add(
                        TgCloudDaemonScriptBuilder.StagedRemoteFile(
                            fileName = ".${TgCloudDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.tmp",
                            payloadBytes = scriptBytes,
                            modeOctal = "600",
                        ),
                    )
                }
                add(
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = ".${TgCloudDaemonScriptBuilder.REMOTE_CONFIG_NAME}.tmp",
                        payloadBytes = configBytes,
                        modeOctal = "600",
                    ),
                )
                if (stateBytes != null) {
                    add(
                        TgCloudDaemonScriptBuilder.StagedRemoteFile(
                            fileName = ".${TgCloudDaemonScriptBuilder.REMOTE_STATE_NAME}.tmp",
                            payloadBytes = stateBytes,
                            modeOctal = "600",
                        ),
                    )
                }
            }

            val installExec = if (session.supportsSftp) {
                stageRemoteFiles(session, filesToStage)
                session.exec(
                    command = TgCloudDaemonScriptBuilder.buildInstallAndStartDaemonScript(
                        promoteScriptTmp = needsScriptUpload,
                        promoteConfigTmp = true,
                        promoteStateTmp = stateBytes != null,
                    ),
                    timeoutMillis = commandTimeoutMillis,
                )
            } else {
                val stageScript = TgCloudDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                val installScript = TgCloudDaemonScriptBuilder.buildInstallAndStartDaemonScript(
                    promoteScriptTmp = needsScriptUpload,
                    promoteConfigTmp = true,
                    promoteStateTmp = stateBytes != null,
                )
                session.exec(
                    command = "$stageScript\n$installScript",
                    timeoutMillis = stageTimeoutMillis,
                )
            }

            if (installExec.exitCode != 0) {
                throw IllegalStateException(
                    "部署或启动 Telegram 云端守护进程失败（exit=${installExec.exitCode}）：${installExec.cleanTail}",
                )
            }

            TgCloudDaemonScriptBuilder.parseEnvironmentProbeOutput(
                rawOutput = installExec.output,
                transportLabel = session.transportLabel,
            ) ?: executeEnvironmentProbe(session)
        }
    }

    override suspend fun pushConfigAndReload(
        serverId: String,
        config: TgCloudRemoteConfigDto,
    ): Result<Unit> = runGatewayCall {
        withRemoteSession(serverId = serverId) { session ->
            val prepResult = session.exec(
                command = TgCloudDaemonScriptBuilder.buildPrepareDirectoryScript(),
                timeoutMillis = commandTimeoutMillis,
            )
            if (prepResult.exitCode != 0) {
                throw IllegalStateException(
                    "准备远端配置目录失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
                )
            }

            val detectedVersion = TgCloudDaemonScriptBuilder.parsePrepareScriptVersion(prepResult.output)
            val needsScriptUpgrade = detectedVersion != null &&
                detectedVersion != TgCloudDaemonScriptBuilder.CURRENT_SCRIPT_VERSION

            val configBytes = json.encodeToString(config).toByteArray(StandardCharsets.UTF_8)
            val scriptBytes = if (needsScriptUpgrade) {
                TgCloudDaemonScriptBuilder.buildPythonDaemonScript().toByteArray(StandardCharsets.UTF_8)
            } else {
                null
            }
            val filesToStage = buildList {
                if (scriptBytes != null) {
                    add(
                        TgCloudDaemonScriptBuilder.StagedRemoteFile(
                            fileName = ".${TgCloudDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.tmp",
                            payloadBytes = scriptBytes,
                            modeOctal = "600",
                        ),
                    )
                }
                add(
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = ".${TgCloudDaemonScriptBuilder.REMOTE_CONFIG_NAME}.tmp",
                        payloadBytes = configBytes,
                        modeOctal = "600",
                    ),
                )
            }

            if (session.supportsSftp) {
                stageRemoteFiles(session, filesToStage)
                val reloadResult = session.exec(
                    command = TgCloudDaemonScriptBuilder.buildPromoteConfigAndReloadScript(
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
                val stageScript = TgCloudDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                val promoteScript = TgCloudDaemonScriptBuilder.buildPromoteConfigAndReloadScript(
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
    ): Result<TgCloudPullResult> = runGatewayCall {
        withRemoteSession(serverId = serverId) { session ->
            val useSftp = session.supportsSftp
            val statusExec = session.exec(
                command = TgCloudDaemonScriptBuilder.buildPullStatusScript(
                    includePayloads = !useSftp,
                    afterEpochMillis = afterEpochMillis,
                ),
                timeoutMillis = commandTimeoutMillis,
            )
            val pullStatus = TgCloudDaemonScriptBuilder.parsePullStatusOutput(statusExec.output)
                ?: throw IllegalStateException(
                    "无法解析远端守护进程状态（exit=${statusExec.exitCode}）：${statusExec.cleanTail}",
                )

            var rawStateText: String? = null
            var parsedState: TgCloudRemoteStateDto? = null
            var parsedEvents: List<TgCloudHitEvent> = emptyList()

            if (useSftp) {
                session.withSftp(timeoutMillis = commandTimeoutMillis) { client ->
                    val remoteDir = resolveRemoteTgMonitorDir(client.homeDirectory)
                    rawStateText = readOptionalRemoteText(
                        client = client,
                        remotePath = "$remoteDir/${TgCloudDaemonScriptBuilder.REMOTE_STATE_NAME}",
                        tailIfLarger = false,
                    )
                    parsedState = decodeOptionalState(rawStateText)

                    val eventsText = readOptionalRemoteText(
                        client = client,
                        remotePath = "$remoteDir/${TgCloudDaemonScriptBuilder.REMOTE_EVENTS_NAME}",
                        tailIfLarger = true,
                    )
                    parsedEvents = decodeFilteredEvents(eventsText, afterEpochMillis)
                }
            } else {
                rawStateText = TgCloudDaemonScriptBuilder.extractMarkedGzipBase64Text(
                    rawOutput = statusExec.output,
                    beginMarker = TgCloudDaemonScriptBuilder.STATE_B64_BEGIN_MARKER,
                    endMarker = TgCloudDaemonScriptBuilder.STATE_B64_END_MARKER,
                )
                parsedState = decodeOptionalState(rawStateText)

                val eventsText = TgCloudDaemonScriptBuilder.extractMarkedGzipBase64Text(
                    rawOutput = statusExec.output,
                    beginMarker = TgCloudDaemonScriptBuilder.EVENTS_B64_BEGIN_MARKER,
                    endMarker = TgCloudDaemonScriptBuilder.EVENTS_B64_END_MARKER,
                )
                parsedEvents = decodeFilteredEvents(eventsText, afterEpochMillis)
            }

            TgCloudPullResult(
                daemonRunning = pullStatus.daemonRunning,
                keepAliveModeLabel = pullStatus.keepAliveModeLabel,
                state = parsedState,
                rawStateJson = rawStateText,
                events = parsedEvents,
                installedScriptVersion = pullStatus.installedScriptVersion,
            )
        }
    }

    override suspend fun sendRemoteTestPush(
        serverId: String,
        config: TgCloudRemoteConfigDto,
    ): Result<Unit> = runGatewayCall {
        if (!config.pushChannels.hasAnyConfiguredChannel) {
            throw IllegalArgumentException("请先启用并配置至少一个推送通道（Telegram / Bark / Webhook）")
        }

        val scriptBytes = TgCloudDaemonScriptBuilder.buildPythonDaemonScript()
            .toByteArray(StandardCharsets.UTF_8)
        val testConfigBytes = json.encodeToString(config).toByteArray(StandardCharsets.UTF_8)
        val filesToStage = listOf(
            TgCloudDaemonScriptBuilder.StagedRemoteFile(
                fileName = ".${TgCloudDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.tmp",
                payloadBytes = scriptBytes,
                modeOctal = "600",
            ),
            TgCloudDaemonScriptBuilder.StagedRemoteFile(
                fileName = TgCloudDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME,
                payloadBytes = testConfigBytes,
                modeOctal = "600",
            ),
        )

        withRemoteSession(serverId = serverId) { session ->
            val exec = if (session.supportsSftp) {
                val prepResult = session.exec(
                    command = TgCloudDaemonScriptBuilder.buildPrepareDirectoryScript(),
                    timeoutMillis = commandTimeoutMillis,
                )
                if (prepResult.exitCode != 0) {
                    throw IllegalStateException(
                        "初始化远端测试环境失败（exit=${prepResult.exitCode}）：${prepResult.cleanTail}",
                    )
                }
                stageRemoteFiles(session, filesToStage)
                try {
                    session.exec(
                        command = TgCloudDaemonScriptBuilder.buildTestPushCommand(
                            promoteScriptTmp = true,
                            useTempConfig = true,
                        ),
                        timeoutMillis = commandTimeoutMillis,
                    )
                } finally {
                    withContext(NonCancellable) {
                        runCatching {
                            session.withSftp(timeoutMillis = commandTimeoutMillis) { client ->
                                val remoteTestPath =
                                    "${resolveRemoteTgMonitorDir(client.homeDirectory)}/${TgCloudDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME}"
                                client.delete(remoteTestPath, isDirectory = false)
                            }
                        }
                    }
                }
            } else {
                val cleanupTrap =
                    """trap 'rm -f "${'$'}HOME/${TgCloudDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/${TgCloudDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME}" 2>/dev/null || true' EXIT HUP INT TERM"""
                val stageScript = TgCloudDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                val testPushScript = TgCloudDaemonScriptBuilder.buildTestPushCommand(
                    promoteScriptTmp = true,
                    useTempConfig = true,
                )
                session.exec(
                    command = "$cleanupTrap\n$stageScript\nset +e\n$testPushScript",
                    timeoutMillis = stageTimeoutMillis,
                )
            }

            val parsed = TgCloudDaemonScriptBuilder.parseTestPushOutput(exec.output)
            if (exec.exitCode != 0 || parsed?.first == false) {
                val detail = parsed?.second?.takeIf { it.isNotBlank() } ?: exec.cleanTail
                throw IllegalStateException("远端测试推送失败：$detail")
            }
        }
    }

    override suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        config: TgCloudRemoteConfigDto,
    ): Result<TgCloudEnvProbe> {
        val cleanFromId = fromServerId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanToId = toServerId.trim()
        if (cleanToId.isEmpty()) {
            return Result.failure(IllegalArgumentException("目标托管服务器 ID 不能为空"))
        }
        if (cleanFromId == cleanToId) {
            return deployOrUpgradeDaemon(serverId = cleanToId, config = config, initialStateJson = null)
        }

        val carriedStateJson = if (cleanFromId != null) {
            pullStateAndEvents(serverId = cleanFromId, afterEpochMillis = Long.MAX_VALUE)
                .getOrNull()
                ?.rawStateJson
        } else {
            null
        }

        val deployResult = deployOrUpgradeDaemon(
            serverId = cleanToId,
            config = config,
            initialStateJson = carriedStateJson,
        )
        if (deployResult.isFailure) {
            return deployResult
        }

        if (cleanFromId != null) {
            uninstallAndWipe(cleanFromId)
        }
        return deployResult
    }

    override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = runGatewayCall {
        withRemoteSession(serverId = serverId) { session ->
            val exec = session.exec(
                command = TgCloudDaemonScriptBuilder.buildUninstallAndWipeScript(),
                timeoutMillis = commandTimeoutMillis,
            )
            if (exec.exitCode != 0) {
                throw IllegalStateException(
                    "卸载并擦除远端守护文件失败（exit=${exec.exitCode}）：${exec.cleanTail}",
                )
            }
        }
    }

    private suspend fun <T> withRemoteSession(
        serverId: String,
        block: suspend (RemoteOperationSession) -> T,
    ): T {
        val (profile, primaryRequest) = resolveRemoteTarget(serverId)
        return try {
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
                    return runWithHandshakeRetry(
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
        override val transportLabel: String = SshConnectionMode.DIRECT_SSH.label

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

        override val transportLabel: String = request.connectionMode.label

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
    ): TgCloudEnvProbe {
        val exec = session.exec(
            command = TgCloudDaemonScriptBuilder.buildEnvironmentProbeScript(),
            timeoutMillis = commandTimeoutMillis,
        )
        if (exec.exitCode != 0) {
            throw IllegalStateException(
                "远端环境探测失败（exit=${exec.exitCode}）：${exec.cleanTail}",
            )
        }
        return TgCloudDaemonScriptBuilder.parseEnvironmentProbeOutput(
            rawOutput = exec.output,
            transportLabel = session.transportLabel,
        ) ?: throw IllegalStateException("无法解析远端 VPS 环境探测结果：${exec.cleanTail}")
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
        files: List<TgCloudDaemonScriptBuilder.StagedRemoteFile>,
    ) {
        if (files.isEmpty()) return
        if (session.supportsSftp) {
            session.withSftp(timeoutMillis = commandTimeoutMillis) { client ->
                val remoteDir = resolveRemoteTgMonitorDir(client.homeDirectory)
                files.forEach { file ->
                    client.uploadBytes(
                        remotePath = "$remoteDir/${file.fileName}",
                        bytes = file.payloadBytes,
                        overwrite = true,
                    )
                }
            }
        } else {
            val stageScript = TgCloudDaemonScriptBuilder.buildStageFilesViaPythonScript(files)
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

    private fun decodeOptionalState(stateText: String?): TgCloudRemoteStateDto? {
        if (stateText.isNullOrBlank()) return null
        return runCatching {
            json.decodeFromString<TgCloudRemoteStateDto>(stateText)
        }.getOrNull()
    }

    private fun decodeFilteredEvents(
        eventsText: String?,
        afterEpochMillis: Long,
    ): List<TgCloudHitEvent> {
        if (eventsText.isNullOrBlank()) return emptyList()
        return eventsText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                runCatching {
                    json.decodeFromString<TgCloudHitEvent>(line)
                }.getOrNull()
            }
            .filter { it.occurredAtEpochMillis > afterEpochMillis }
            .sortedByDescending { it.occurredAtEpochMillis }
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
                    "当前主机「${profile.displayName}」使用探针终端免密连接，但探针终端传输通道尚未就绪",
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

            SshExecOutcome(
                output = out.toString(),
                exitCode = exitCode ?: 0,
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
            get() = TgCloudDaemonScriptBuilder.stripAnsi(output)
                .replace("\r\n", "\n")
                .trim()
                .takeLast(280)
                .ifBlank { "无输出" }
    }

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MILLIS: Long = 35_000L
        const val DEFAULT_STAGE_TIMEOUT_MILLIS: Long = 90_000L
        const val DEFAULT_MAX_HANDSHAKE_RETRIES: Int = 1
        const val DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS: Long = 1_200L
        private const val MAX_REMOTE_STATE_BYTES: Long = 1024L * 1024L
        internal const val MAX_CAPTURED_OUTPUT_CHARS: Int = 3 * 1024 * 1024
        private val CJK_CHAR_REGEX = Regex("""[\u4E00-\u9FFF]""")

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
                        "SSH 握手被远端中断（建议将 VPS IP 加入 VPN 直连规则或切换为「探针终端」）"
                    }

                chain.any { it is SocketTimeoutException } ||
                    throwable is TimeoutCancellationException ||
                    combined.contains("Read timed out", ignoreCase = true) ||
                    combined.contains("connect timed out", ignoreCase = true) ||
                    combined.contains("SocketTimeoutException", ignoreCase = true) ->
                    if (isPanel) {
                        "探针终端连接超时，请检查探针面板与目标节点网络连通性后重试"
                    } else {
                        "SSH 连接握手超时（请检查服务器端口连通性或切换为「探针终端」）"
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
                    combined.contains("Broken pipe", ignoreCase = true) ->
                    if (isPanel) {
                        "探针终端连接被重置或中断，请稍后重试"
                    } else {
                        "SSH 握手连接被重置或中断（建议将 VPS IP 设为 VPN 直连或切换为「探针终端」）"
                    }

                chain.any { it is UnknownHostException } ||
                    combined.contains("UnknownHostException", ignoreCase = true) ||
                    combined.contains("Unable to resolve host", ignoreCase = true) ->
                    "无法解析服务器域名，请检查主机地址拼写或 DNS 设置"

                chain.any { it is NoRouteToHostException || it is PortUnreachableException } ||
                    combined.contains("No route to host", ignoreCase = true) ||
                    combined.contains("Network is unreachable", ignoreCase = true) ->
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

        internal fun resolveRemoteTgMonitorDir(homeDirectory: String): String {
            val cleanHome = homeDirectory.trim().trimEnd('/')
            return if (cleanHome.isEmpty()) {
                "/${TgCloudDaemonScriptBuilder.REMOTE_BASE_DIR_REL}"
            } else {
                "$cleanHome/${TgCloudDaemonScriptBuilder.REMOTE_BASE_DIR_REL}"
            }
        }
    }
}
