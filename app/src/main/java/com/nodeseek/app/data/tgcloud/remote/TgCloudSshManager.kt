package com.nodeseek.app.data.tgcloud.remote

import androidx.compose.runtime.Immutable
import com.nodeseek.app.data.remote.RemoteHostSshExecutor
import com.nodeseek.app.data.remote.RemoteOperationSession
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshMultiplexedSessionTransport
import com.nodeseek.app.domain.ssh.SshSftpTransport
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.util.UUID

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
    val scriptVersion: Int = TgCloudDaemonScriptBuilder.CURRENT_SCRIPT_VERSION,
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
    val serverNowEpochMillis: Long = 0L,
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
 * and Nezha v1 / Komari Probe Panel WebSocket Terminal (`PANEL_TERMINAL`), backed by the shared
 * [RemoteHostSshExecutor] (shared cross-module per-server lock, strict non-null exit enforcement,
 * unique per-call temp filenames, secret-redacted diagnostics, and non-silent migration warnings).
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

    override suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe> =
        executor.runGatewayCall {
            executor.withRemoteSession(serverId = serverId) { session ->
                executeEnvironmentProbe(session)
            }
        }

    override suspend fun deployOrUpgradeDaemon(
        serverId: String,
        config: TgCloudRemoteConfigDto,
        initialStateJson: String?,
    ): Result<TgCloudEnvProbe> = executor.runGatewayCall {
        val secretTokens = collectConfigSecrets(config)
        val opToken = uniqueOpToken()
        val scriptTmpName = ".${TgCloudDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.$opToken.tmp"
        val configTmpName = ".${TgCloudDaemonScriptBuilder.REMOTE_CONFIG_NAME}.$opToken.tmp"
        val stateTmpName = ".${TgCloudDaemonScriptBuilder.REMOTE_STATE_NAME}.$opToken.tmp"

        executor.withRemoteSession(serverId = serverId) { session ->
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
                            fileName = scriptTmpName,
                            payloadBytes = scriptBytes,
                            modeOctal = "600",
                        ),
                    )
                }
                add(
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = configTmpName,
                        payloadBytes = configBytes,
                        modeOctal = "600",
                    ),
                )
                if (stateBytes != null) {
                    add(
                        TgCloudDaemonScriptBuilder.StagedRemoteFile(
                            fileName = stateTmpName,
                            payloadBytes = stateBytes,
                            modeOctal = "600",
                        ),
                    )
                }
            }

            val installScript = TgCloudDaemonScriptBuilder.buildInstallAndStartDaemonScript(
                promoteScriptTmp = needsScriptUpload,
                promoteConfigTmp = true,
                promoteStateTmp = stateBytes != null,
                scriptTmpName = scriptTmpName,
                configTmpName = configTmpName,
                stateTmpName = stateTmpName,
            )

            val installExec = if (session.supportsSftp) {
                stageRemoteFiles(session, filesToStage, secretTokens)
                try {
                    session.exec(
                        command = installScript,
                        timeoutMillis = commandTimeoutMillis,
                    )
                } finally {
                    cleanupSftpTempFilesBestEffort(
                        session = session,
                        fileNames = filesToStage.map { it.fileName },
                    )
                }
            } else {
                val trapPaths = filesToStage.joinToString(" ") {
                    """"${'$'}HOME/${TgCloudDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/${it.fileName}""""
                }
                val cleanupTrap = """trap 'rm -f $trapPaths 2>/dev/null || true' EXIT HUP INT TERM"""
                val stageScript = TgCloudDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                session.exec(
                    command = "$cleanupTrap\n$stageScript\n$installScript",
                    timeoutMillis = stageTimeoutMillis,
                )
            }

            if (installExec.exitCode != 0) {
                throw IllegalStateException(
                    "部署或启动 Telegram 云端守护进程失败（exit=${installExec.exitCode}）：${installExec.cleanTailRedacted(secretTokens)}",
                )
            }

            val postProbe = TgCloudDaemonScriptBuilder.parseEnvironmentProbeOutput(
                rawOutput = installExec.output,
                transportLabel = session.transportLabel,
            ) ?: executeEnvironmentProbe(session)

            if (!postProbe.isDaemonRunning) {
                throw IllegalStateException(
                    "Telegram 云端守护进程部署后未能保持运行状态（keepAlive=${postProbe.keepAliveModeLabel.ifBlank { "未知" }}），请检查远端日志 ~/.anode/tg_monitor/daemon.log",
                )
            }
            postProbe
        }
    }

    override suspend fun pushConfigAndReload(
        serverId: String,
        config: TgCloudRemoteConfigDto,
    ): Result<Unit> = executor.runGatewayCall {
        val secretTokens = collectConfigSecrets(config)
        val opToken = uniqueOpToken()
        val scriptTmpName = ".${TgCloudDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.$opToken.tmp"
        val configTmpName = ".${TgCloudDaemonScriptBuilder.REMOTE_CONFIG_NAME}.$opToken.tmp"

        executor.withRemoteSession(serverId = serverId) { session ->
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
            // Missing script (detectedVersion == null) OR outdated version both trigger re-upload.
            val needsScriptUpgrade =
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
                            fileName = scriptTmpName,
                            payloadBytes = scriptBytes,
                            modeOctal = "600",
                        ),
                    )
                }
                add(
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = configTmpName,
                        payloadBytes = configBytes,
                        modeOctal = "600",
                    ),
                )
            }

            val promoteScript = TgCloudDaemonScriptBuilder.buildPromoteConfigAndReloadScript(
                promoteScriptTmp = needsScriptUpgrade,
                scriptTmpName = scriptTmpName,
                configTmpName = configTmpName,
            )

            if (session.supportsSftp) {
                stageRemoteFiles(session, filesToStage, secretTokens)
                val reloadResult = try {
                    session.exec(
                        command = promoteScript,
                        timeoutMillis = commandTimeoutMillis,
                    )
                } finally {
                    cleanupSftpTempFilesBestEffort(
                        session = session,
                        fileNames = filesToStage.map { it.fileName },
                    )
                }
                if (reloadResult.exitCode != 0) {
                    throw IllegalStateException(
                        "热更远端配置失败（exit=${reloadResult.exitCode}）：${reloadResult.cleanTailRedacted(secretTokens)}",
                    )
                }
            } else {
                val trapPaths = filesToStage.joinToString(" ") {
                    """"${'$'}HOME/${TgCloudDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/${it.fileName}""""
                }
                val cleanupTrap = """trap 'rm -f $trapPaths 2>/dev/null || true' EXIT HUP INT TERM"""
                val stageScript = TgCloudDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                val combinedResult = session.exec(
                    command = "$cleanupTrap\n$stageScript\n$promoteScript",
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
    ): Result<TgCloudPullResult> = executor.runGatewayCall {
        executor.withRemoteSession(serverId = serverId) { session ->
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
                    rawStateText = executor.readOptionalRemoteText(
                        client = client,
                        remotePath = "$remoteDir/${TgCloudDaemonScriptBuilder.REMOTE_STATE_NAME}",
                        tailIfLarger = false,
                    )
                    parsedState = decodeOptionalState(rawStateText)

                    val eventsText = executor.readOptionalRemoteText(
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
                serverNowEpochMillis = pullStatus.serverNowEpochMillis,
            )
        }
    }

    override suspend fun sendRemoteTestPush(
        serverId: String,
        config: TgCloudRemoteConfigDto,
    ): Result<Unit> = executor.runGatewayCall {
        if (!config.pushChannels.hasAnyConfiguredChannel) {
            throw IllegalArgumentException("请先启用并配置至少一个推送通道（Telegram / Bark / Webhook）")
        }

        val secretTokens = collectConfigSecrets(config)
        val opToken = uniqueOpToken()
        val testScriptTmpName = ".${TgCloudDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.testpush.$opToken.tmp"
        val testConfigName = ".test_push_config.$opToken.json"
        val testConfigBytes = json.encodeToString(config).toByteArray(StandardCharsets.UTF_8)

        executor.withRemoteSession(serverId = serverId) { session ->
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
                val detectedVersion = TgCloudDaemonScriptBuilder.parsePrepareScriptVersion(prepResult.output)
                val needsScriptUpload =
                    detectedVersion != TgCloudDaemonScriptBuilder.CURRENT_SCRIPT_VERSION
                val filesToStage = buildList {
                    if (needsScriptUpload) {
                        add(
                            TgCloudDaemonScriptBuilder.StagedRemoteFile(
                                fileName = testScriptTmpName,
                                payloadBytes = TgCloudDaemonScriptBuilder.buildPythonDaemonScript()
                                    .toByteArray(StandardCharsets.UTF_8),
                                modeOctal = "600",
                            ),
                        )
                    }
                    add(
                        TgCloudDaemonScriptBuilder.StagedRemoteFile(
                            fileName = testConfigName,
                            payloadBytes = testConfigBytes,
                            modeOctal = "600",
                        ),
                    )
                }
                stageRemoteFiles(session, filesToStage, secretTokens)
                try {
                    session.exec(
                        command = TgCloudDaemonScriptBuilder.buildTestPushCommand(
                            promoteScriptTmp = needsScriptUpload,
                            useTempConfig = true,
                            stagedScriptTmpName = testScriptTmpName,
                            testConfigName = testConfigName,
                        ),
                        timeoutMillis = commandTimeoutMillis,
                    )
                } finally {
                    cleanupSftpTempFilesBestEffort(
                        session = session,
                        fileNames = buildList {
                            add(testConfigName)
                            if (needsScriptUpload) add(testScriptTmpName)
                        },
                    )
                }
            } else {
                val filesToStage = listOf(
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = testScriptTmpName,
                        payloadBytes = TgCloudDaemonScriptBuilder.buildPythonDaemonScript()
                            .toByteArray(StandardCharsets.UTF_8),
                        modeOctal = "600",
                    ),
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = testConfigName,
                        payloadBytes = testConfigBytes,
                        modeOctal = "600",
                    ),
                )
                val cleanupTrap =
                    """trap 'rm -f "${'$'}HOME/${TgCloudDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/$testConfigName" "${'$'}HOME/${TgCloudDaemonScriptBuilder.REMOTE_BASE_DIR_REL}/$testScriptTmpName" 2>/dev/null || true' EXIT HUP INT TERM"""
                val stageScript = TgCloudDaemonScriptBuilder.buildStageFilesViaPythonScript(filesToStage)
                val testPushScript = TgCloudDaemonScriptBuilder.buildTestPushCommand(
                    promoteScriptTmp = true,
                    useTempConfig = true,
                    stagedScriptTmpName = testScriptTmpName,
                    testConfigName = testConfigName,
                )
                session.exec(
                    command = "$cleanupTrap\n$stageScript\nset +e\n$testPushScript",
                    timeoutMillis = stageTimeoutMillis,
                )
            }

            val parsed = TgCloudDaemonScriptBuilder.parseTestPushOutput(exec.output)
            if (exec.exitCode != 0 || parsed == null || !parsed.first) {
                val rawDetail = parsed?.second?.takeIf { it.isNotBlank() }
                    ?: exec.cleanTailRedacted(secretTokens).takeIf { it != "无输出" }
                    ?: "远端未返回测试推送结果标记"
                throw IllegalStateException("远端测试推送失败：${redactSecrets(rawDetail, config)}")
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

        val deployedProbe = deployResult.getOrThrow()
        if (cleanFromId != null) {
            val wipeResult = uninstallAndWipe(cleanFromId)
            if (wipeResult.isFailure) {
                val wipeErr = redactSecrets(
                    wipeResult.exceptionOrNull()?.message?.trim().orEmpty()
                        .ifBlank { "无法连接或清理旧托管主机" },
                    config,
                )
                return Result.success(
                    deployedProbe.copy(
                        warningSummary = "新主机已部署运行，但旧主机清理失败（请手动停用旧主机守护进程以防双活）：$wipeErr",
                    ),
                )
            }
        }
        return Result.success(deployedProbe)
    }

    override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = executor.runGatewayCall {
        executor.withRemoteSession(serverId = serverId) { session ->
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

    private suspend fun stageRemoteFiles(
        session: RemoteOperationSession,
        files: List<TgCloudDaemonScriptBuilder.StagedRemoteFile>,
        secretTokens: List<String> = emptyList(),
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
                    "通过终端安全写入远端文件失败（exit=${stageResult.exitCode}）：${stageResult.cleanTailRedacted(secretTokens)}",
                )
            }
        }
    }

    private suspend fun cleanupSftpTempFilesBestEffort(
        session: RemoteOperationSession,
        fileNames: List<String>,
    ) {
        if (fileNames.isEmpty() || !session.supportsSftp) return
        withContext(NonCancellable) {
            runCatching {
                session.withSftp(timeoutMillis = CLEANUP_SFTP_TIMEOUT_MILLIS) { client ->
                    val remoteDir = resolveRemoteTgMonitorDir(client.homeDirectory)
                    fileNames.forEach { name ->
                        runCatching {
                            client.delete("$remoteDir/$name", isDirectory = false)
                        }
                    }
                }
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

    private fun uniqueOpToken(): String =
        UUID.randomUUID().toString().replace("-", "").take(12)

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MILLIS: Long = RemoteHostSshExecutor.DEFAULT_COMMAND_TIMEOUT_MILLIS
        const val DEFAULT_STAGE_TIMEOUT_MILLIS: Long = 90_000L
        private const val CLEANUP_SFTP_TIMEOUT_MILLIS: Long = 10_000L
        const val DEFAULT_MAX_HANDSHAKE_RETRIES: Int = RemoteHostSshExecutor.DEFAULT_MAX_HANDSHAKE_RETRIES
        const val DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS: Long = RemoteHostSshExecutor.DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS
        internal const val MAX_CAPTURED_OUTPUT_CHARS: Int = RemoteHostSshExecutor.MAX_CAPTURED_OUTPUT_CHARS

        internal fun collectConfigSecrets(config: TgCloudRemoteConfigDto?): List<String> {
            if (config == null) return emptyList()
            return buildList {
                config.pushChannels.telegram.botToken.trim().takeIf { it.length >= 4 }?.let(::add)
                config.pushChannels.bark.deviceKey.trim().takeIf { it.length >= 4 }?.let(::add)
                config.pushChannels.webhook.secretValue.trim().takeIf { it.length >= 4 }?.let(::add)
                config.pushChannels.webhook.customHeaders.values.forEach { v ->
                    v.trim().takeIf { it.length >= 4 }?.let(::add)
                }
                addAll(RemoteHostSshExecutor.extractProxyCredentialTokens(config.outboundProxyUrl))
                addAll(RemoteHostSshExecutor.extractCookieValueTokens(config.nodeSeekAuth.cookieHeader))
                config.nodeSeekAuth.cookies.values.forEach { v ->
                    v.trim().takeIf { it.length >= 4 }?.let(::add)
                }
                config.seekMailOtpConfig.apiKey.trim().takeIf { it.length >= 4 }?.let(::add)
                config.probePanels.forEach { panel ->
                    panel.apiToken.trim().takeIf { it.length >= 4 }?.let(::add)
                }
            }
        }

        internal fun redactSecrets(
            raw: String,
            config: TgCloudRemoteConfigDto? = null,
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

        internal fun resolveRemoteTgMonitorDir(homeDirectory: String): String =
            RemoteHostSshExecutor.resolveRemoteBaseDir(
                homeDirectory = homeDirectory,
                baseDirRel = TgCloudDaemonScriptBuilder.REMOTE_BASE_DIR_REL,
            )
    }
}
