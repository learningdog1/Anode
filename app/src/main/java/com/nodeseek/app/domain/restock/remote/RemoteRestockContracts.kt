package com.nodeseek.app.domain.restock.remote

import androidx.compose.runtime.Immutable
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.StockAnalysisResult
import kotlinx.serialization.Serializable

/**
 * Keep-alive supervision mechanism used for `anode_restockd.py` on the remote VPS.
 */
@Serializable
enum class RemoteKeepAliveMode(
    val displayLabel: String,
    val badgeLabel: String,
) {
    SYSTEMD_SYSTEM("systemd 系统服务", "systemd"),
    SYSTEMD_USER("systemd 用户服务", "systemd --user"),
    CRON_WATCHDOG("cron 看门狗", "cron"),
    NONE("未配置保活", "未运行"),
}

/**
 * Optional periodic alive heartbeat digest pushed by the remote daemon so the user knows
 * the cloud-hosted monitor is still healthy without needing to open the app.
 */
@Serializable
enum class RemoteHeartbeatDigestMode(val displayLabel: String) {
    OFF("关闭"),
    DAILY("每日存活日报"),
    WEEKLY("每周存活周报"),
}

/**
 * Result of pre-flight probing a remote VPS over SSH before deploying or managing the
 * cloud-hosted restock monitor daemon.
 */
@Immutable
@Serializable
data class RemoteEnvProbeResult(
    val python3Available: Boolean = false,
    val pythonVersion: String = "",
    val isRoot: Boolean = false,
    val hasSudoNoPasswd: Boolean = false,
    val hasSystemd: Boolean = false,
    val hasUserSystemd: Boolean = false,
    val hasCrontab: Boolean = false,
    val hasDocker: Boolean = false,
    val dockerDaemonReady: Boolean = false,
    val totalMemoryMb: Long = 0L,
    val availableMemoryMb: Long = 0L,
    val localFlareSolverrReachable: Boolean = false,
    val installedScriptVersion: Int? = null,
    val isDaemonRunning: Boolean = false,
    val keepAliveMode: RemoteKeepAliveMode = RemoteKeepAliveMode.NONE,
    val warningSummary: String? = null,
) {
    val recommendedKeepAliveMode: RemoteKeepAliveMode
        get() = when {
            (isRoot || hasSudoNoPasswd) && hasSystemd -> RemoteKeepAliveMode.SYSTEMD_SYSTEM
            hasUserSystemd -> RemoteKeepAliveMode.SYSTEMD_USER
            hasCrontab -> RemoteKeepAliveMode.CRON_WATCHDOG
            else -> RemoteKeepAliveMode.NONE
        }

    val supportsLoopbackFlareSolverr: Boolean
        get() = hasDocker && dockerDaemonReady

    val isLowMemoryForFlareSolverr: Boolean
        get() = totalMemoryMb in 1L..1023L
}

/**
 * Serializable watch rule synced to `~/.anode/restock/config.json` on the remote VPS.
 */
@Immutable
@Serializable
data class RemoteWatchRuleDto(
    val id: String,
    val title: String,
    val rawUrl: String,
    val resolvedOrderUrl: String,
    val panelType: MerchantPanelType = MerchantPanelType.GENERIC,
    val priceHint: String = "",
    val customInStockKeyword: String = "",
    val customOutOfStockKeyword: String = "",
    val pollIntervalSeconds: Int = DEFAULT_POLL_INTERVAL_SECONDS,
    val isEnabled: Boolean = true,
    val sourceTopicId: Long? = null,
) {
    fun normalized(): RemoteWatchRuleDto = copy(
        title = title.trim(),
        rawUrl = rawUrl.trim(),
        resolvedOrderUrl = resolvedOrderUrl.trim(),
        priceHint = priceHint.trim(),
        customInStockKeyword = customInStockKeyword.trim(),
        customOutOfStockKeyword = customOutOfStockKeyword.trim(),
        pollIntervalSeconds = pollIntervalSeconds.coerceIn(
            MIN_POLL_INTERVAL_SECONDS,
            MAX_POLL_INTERVAL_SECONDS,
        ),
    )

    companion object {
        const val MIN_POLL_INTERVAL_SECONDS: Int = 30
        const val MAX_POLL_INTERVAL_SECONDS: Int = 3600
        const val DEFAULT_POLL_INTERVAL_SECONDS: Int = 60
    }
}

/**
 * Telegram Bot push channel configuration persisted inside `~/.anode/restock/config.json` (`0600`).
 */
@Immutable
@Serializable
data class RemoteTelegramPushDto(
    val enabled: Boolean = false,
    val botToken: String = "",
    val chatId: String = "",
    val messageThreadId: Long? = null,
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    val disableNotification: Boolean = false,
) {
    val isConfigured: Boolean
        get() = enabled && botToken.trim().isNotEmpty() && chatId.trim().isNotEmpty()

    companion object {
        const val DEFAULT_API_BASE_URL: String = "https://api.telegram.org"
    }
}

/**
 * Bark push channel configuration persisted inside `~/.anode/restock/config.json` (`0600`).
 */
@Immutable
@Serializable
data class RemoteBarkPushDto(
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

/**
 * Generic Webhook push channel configuration persisted inside `~/.anode/restock/config.json` (`0600`).
 */
@Immutable
@Serializable
data class RemoteWebhookPushDto(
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

/**
 * Container for all direct push notification channels executed by the remote VPS daemon.
 */
@Immutable
@Serializable
data class RemotePushChannelsDto(
    val telegram: RemoteTelegramPushDto = RemoteTelegramPushDto(),
    val bark: RemoteBarkPushDto = RemoteBarkPushDto(),
    val webhook: RemoteWebhookPushDto = RemoteWebhookPushDto(),
) {
    val hasAnyConfiguredChannel: Boolean
        get() = telegram.isConfigured || bark.isConfigured || webhook.isConfigured
}

/**
 * FlareSolverr client configuration used by the remote VPS daemon (either loopback `127.0.0.1:8191`
 * or an external URL).
 */
@Immutable
@Serializable
data class RemoteFlareSolverrDto(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val maxTimeoutMillis: Int = DEFAULT_MAX_TIMEOUT_MILLIS,
) {
    val normalizedBaseUrl: String
        get() {
            val trimmed = baseUrl.trim()
            if (trimmed.isEmpty()) return ""
            val hasHttpScheme = trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            if (!hasHttpScheme && NON_HTTP_SCHEME_REGEX.containsMatchIn(trimmed)) {
                return ""
            }
            val withScheme = if (hasHttpScheme) trimmed else "http://$trimmed"
            var cleaned = withScheme.trimEnd('/')
            while (cleaned.endsWith("/v1", ignoreCase = true)) {
                cleaned = cleaned.dropLast(3).trimEnd('/')
            }
            val afterScheme = cleaned.substringAfter("://", "")
            if (afterScheme.isBlank()) return ""
            return cleaned
        }

    val isConfigured: Boolean
        get() = enabled && normalizedBaseUrl.isNotEmpty()

    fun normalized(): RemoteFlareSolverrDto = copy(
        baseUrl = normalizedBaseUrl,
        maxTimeoutMillis = maxTimeoutMillis.coerceIn(MIN_MAX_TIMEOUT_MILLIS, MAX_MAX_TIMEOUT_MILLIS),
    )

    companion object {
        const val LOOPBACK_BASE_URL: String = "http://127.0.0.1:8191"
        const val MIN_MAX_TIMEOUT_MILLIS: Int = 15_000
        const val MAX_MAX_TIMEOUT_MILLIS: Int = 120_000
        const val DEFAULT_MAX_TIMEOUT_MILLIS: Int = 60_000
        private val NON_HTTP_SCHEME_REGEX = Regex("""^[A-Za-z][A-Za-z0-9+.-]*:(?!\d)""")
    }
}

/**
 * Complete configuration document synced atomically to `~/.anode/restock/config.json` (`chmod 0600`).
 */
@Immutable
@Serializable
data class RemoteDaemonConfigDto(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val serverAlias: String = "",
    val jitterRatio: Double = DEFAULT_JITTER_RATIO,
    val maxBackoffMultiplier: Int = DEFAULT_MAX_BACKOFF_MULTIPLIER,
    val consecutiveBlockAlertThreshold: Int = DEFAULT_CONSECUTIVE_BLOCK_ALERT_THRESHOLD,
    val heartbeatMode: RemoteHeartbeatDigestMode = RemoteHeartbeatDigestMode.OFF,
    val flareSolverr: RemoteFlareSolverrDto = RemoteFlareSolverrDto(),
    val pushChannels: RemotePushChannelsDto = RemotePushChannelsDto(),
    val watches: List<RemoteWatchRuleDto> = emptyList(),
) {
    fun normalized(): RemoteDaemonConfigDto = copy(
        schemaVersion = CURRENT_SCHEMA_VERSION,
        serverAlias = serverAlias.trim(),
        jitterRatio = jitterRatio.coerceIn(0.0, 0.5),
        maxBackoffMultiplier = maxBackoffMultiplier.coerceIn(1, 64),
        consecutiveBlockAlertThreshold = consecutiveBlockAlertThreshold.coerceIn(0, 100),
        flareSolverr = flareSolverr.normalized(),
        watches = watches.map { it.normalized() },
    )

    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
        const val DEFAULT_JITTER_RATIO: Double = 0.15
        const val DEFAULT_MAX_BACKOFF_MULTIPLIER: Int = 16
        const val DEFAULT_CONSECUTIVE_BLOCK_ALERT_THRESHOLD: Int = 5
    }
}

/**
 * Per-watch runtime state persisted by `anode_restockd.py` inside `~/.anode/restock/state.json`.
 */
@Immutable
@Serializable
data class RemoteWatchRuntimeStateDto(
    val watchId: String,
    val stockStatus: RestockStockStatus = RestockStockStatus.UNKNOWN,
    val alertWaveArmed: Boolean = false,
    val lastCheckedEpochMillis: Long = 0L,
    val lastRestockedEpochMillis: Long = 0L,
    val consecutiveErrors: Int = 0,
    val consecutiveBlocks: Int = 0,
    val currentBackoffMultiplier: Int = 1,
    val lastErrorMessage: String? = null,
    val lastEvidenceSummary: String = "",
    val detectedTitle: String? = null,
    val detectedPriceHint: String? = null,
    val panelType: MerchantPanelType? = null,
)

/**
 * Global runtime snapshot persisted by `anode_restockd.py` inside `~/.anode/restock/state.json`.
 */
@Immutable
@Serializable
data class RemoteDaemonStateDto(
    val scriptVersion: Int = 1,
    val daemonPid: Long? = null,
    val startedAtEpochMillis: Long = 0L,
    val lastHeartbeatEpochMillis: Long = 0L,
    val totalChecksCount: Long = 0L,
    val watches: Map<String, RemoteWatchRuntimeStateDto> = emptyMap(),
)

/**
 * Single deduplicated `OUT_OF_STOCK -> IN_STOCK` wave event recorded in `~/.anode/restock/events.jsonl`.
 */
@Immutable
@Serializable
data class RemoteRestockWaveEventDto(
    val id: String,
    val watchItemId: String,
    val watchTitle: String,
    val resolvedOrderUrl: String,
    val panelType: MerchantPanelType = MerchantPanelType.GENERIC,
    val priceHint: String = "",
    val evidenceSummary: String = "",
    val detectedAtEpochMillis: Long = 0L,
    val sourceTopicId: Long? = null,
)

/**
 * Combined result of pulling remote daemon runtime health, `state.json`, and incremental wave events.
 */
@Immutable
@Serializable
data class RemotePullResult(
    val daemonRunning: Boolean,
    val keepAliveMode: RemoteKeepAliveMode,
    val state: RemoteDaemonStateDto? = null,
    val events: List<RemoteRestockWaveEventDto> = emptyList(),
    val localFlareSolverrReachable: Boolean = false,
    val installedScriptVersion: Int? = null,
    val serverNowEpochMillis: Long = 0L,
)

/**
 * SSH/SFTP remote orchestration contract for Anode's VPS cloud-hosted restock monitor.
 */
interface RemoteRestockGateway {
    suspend fun probeEnvironment(serverId: String): Result<RemoteEnvProbeResult>

    suspend fun deployOrUpgradeDaemon(
        serverId: String,
        config: RemoteDaemonConfigDto,
        initialState: RemoteDaemonStateDto? = null,
    ): Result<RemoteEnvProbeResult>

    suspend fun deployLoopbackFlareSolverr(serverId: String): Result<Unit>

    suspend fun pushConfigAndReload(
        serverId: String,
        config: RemoteDaemonConfigDto,
    ): Result<Unit>

    suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long = 0L,
    ): Result<RemotePullResult>

    suspend fun probeUrlViaRemote(
        serverId: String,
        rawUrl: String,
        customInStockKeyword: String = "",
        customOutOfStockKeyword: String = "",
        flareSolverr: RemoteFlareSolverrDto = RemoteFlareSolverrDto(false, ""),
    ): Result<StockAnalysisResult>

    suspend fun sendRemoteTestPush(
        serverId: String,
        config: RemoteDaemonConfigDto,
    ): Result<Unit>

    suspend fun uninstallAndWipe(serverId: String): Result<Unit>

    suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        config: RemoteDaemonConfigDto,
    ): Result<RemoteEnvProbeResult>
}
