package com.nodeseek.app.domain.tgcloud

import androidx.compose.runtime.Immutable
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/**
 * Polling frequency tiers for the 24/7 VPS Telegram Cloud Monitor daemon (`anode_tg_monitord.py`).
 */
@Serializable
enum class TgCloudPollingTier(
    val wireName: String,
    val displayName: String,
    val subtitle: String,
    val rssKeywordIntervalSeconds: Int,
    val fleetProbeIntervalSeconds: Int,
    val seekMailOtpIntervalSeconds: Int,
    val inboxIntervalSeconds: Int,
    val trackedReplyIntervalSeconds: Int,
    val overseasPromoIntervalSeconds: Int,
    val communityActivityIntervalSeconds: Int,
    val assetRenewalIntervalSeconds: Int,
) {
    FAST(
        wireName = "fast",
        displayName = "极速模式",
        subtitle = "更低延迟：RSS/探针 15s · 站内消息 25s · OTP 10s",
        rssKeywordIntervalSeconds = 15,
        fleetProbeIntervalSeconds = 15,
        seekMailOtpIntervalSeconds = 10,
        inboxIntervalSeconds = 25,
        trackedReplyIntervalSeconds = 90,
        overseasPromoIntervalSeconds = 150,
        communityActivityIntervalSeconds = 150,
        assetRenewalIntervalSeconds = 21_600,
    ),
    STANDARD(
        wireName = "standard",
        displayName = "标准均衡",
        subtitle = "推荐默认：RSS/探针 30s · 站内消息 45s · OTP 15s",
        rssKeywordIntervalSeconds = 30,
        fleetProbeIntervalSeconds = 30,
        seekMailOtpIntervalSeconds = 15,
        inboxIntervalSeconds = 45,
        trackedReplyIntervalSeconds = 180,
        overseasPromoIntervalSeconds = 300,
        communityActivityIntervalSeconds = 300,
        assetRenewalIntervalSeconds = 43_200,
    ),
    ECO(
        wireName = "eco",
        displayName = "省流低频",
        subtitle = "更低请求频率：RSS/探针 60s · 站内消息 90s · OTP 30s",
        rssKeywordIntervalSeconds = 60,
        fleetProbeIntervalSeconds = 60,
        seekMailOtpIntervalSeconds = 30,
        inboxIntervalSeconds = 90,
        trackedReplyIntervalSeconds = 360,
        overseasPromoIntervalSeconds = 600,
        communityActivityIntervalSeconds = 600,
        assetRenewalIntervalSeconds = 86_400,
    ),
    ;

    fun intervalSecondsFor(moduleId: TgCloudModuleId): Int = when (moduleId) {
        TgCloudModuleId.INBOX -> inboxIntervalSeconds
        TgCloudModuleId.RADAR_KEYWORD -> rssKeywordIntervalSeconds
        TgCloudModuleId.RADAR_TRACKED -> trackedReplyIntervalSeconds
        TgCloudModuleId.FLEET_PROBE -> fleetProbeIntervalSeconds
        TgCloudModuleId.ASSET_RENEWAL -> assetRenewalIntervalSeconds
        TgCloudModuleId.OVERSEAS_PROMO -> overseasPromoIntervalSeconds
        TgCloudModuleId.COMMUNITY_ACTIVITY -> communityActivityIntervalSeconds
        TgCloudModuleId.SEEK_MAIL_OTP -> seekMailOtpIntervalSeconds
    }

    companion object {
        fun fromWireName(raw: String?): TgCloudPollingTier {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull {
                it.wireName.equals(clean, ignoreCase = true) ||
                    it.name.equals(clean, ignoreCase = true)
            } ?: STANDARD
        }
    }
}

/**
 * Overall health state of the VPS Telegram Cloud Monitor host.
 */
@Serializable
enum class TgCloudHealthState(val displayName: String) {
    UNCONFIGURED("未配置"),
    DEPLOYING("部署中"),
    HEALTHY("云端运行中"),
    PARTIAL_DEGRADED("部分模块降级"),
    OFFLINE_FALLBACK("云端离线已回退本地"),
}

/**
 * Independent worker modules executed by `anode_tg_monitord.py`.
 */
@Serializable
enum class TgCloudModuleId(
    val wireName: String,
    val displayName: String,
    val requiresNodeSeekCookie: Boolean = false,
    val requiresSeekMailKey: Boolean = false,
) {
    INBOX(
        wireName = "inbox",
        displayName = "站内回复 / @提及 / 私信",
        requiresNodeSeekCookie = true,
    ),
    RADAR_KEYWORD(
        wireName = "radar_keyword",
        displayName = "关键词雷达 (RSS)",
    ),
    RADAR_TRACKED(
        wireName = "radar_tracked",
        displayName = "关注帖追更",
        requiresNodeSeekCookie = true,
    ),
    FLEET_PROBE(
        wireName = "fleet_probe",
        displayName = "探针离线 / 恢复 / 流量",
    ),
    ASSET_RENEWAL(
        wireName = "asset_renewal",
        displayName = "续费 / 域名 RDAP / TLS 证书",
    ),
    OVERSEAS_PROMO(
        wireName = "overseas_promo",
        displayName = "海外促销情报 (LET)",
    ),
    COMMUNITY_ACTIVITY(
        wireName = "community_activity",
        displayName = "社区抽奖与福利活动",
    ),
    SEEK_MAIL_OTP(
        wireName = "seek_mail_otp",
        displayName = "Seek 邮箱验证码",
        requiresSeekMailKey = true,
    ),
    ;

    val supportedNotificationTypes: Set<TelegramNotificationType>
        get() = TelegramNotificationType.entries
            .filter { it.tgCloudModuleIdOrNull() == this }
            .toSet()

    companion object {
        val ALL_SUPPORTED_TELEGRAM_TYPES: Set<TelegramNotificationType> =
            TelegramNotificationType.entries
                .filter { it.tgCloudModuleIdOrNull() != null }
                .toSet()

        fun fromWireName(raw: String?): TgCloudModuleId? {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return null
            return entries.firstOrNull {
                it.wireName.equals(clean, ignoreCase = true) ||
                    it.name.equals(clean, ignoreCase = true)
            }
        }
    }
}

/**
 * Maps a [TelegramNotificationType] to its owning cloud daemon module, or `null` for types that
 * are intentionally excluded from the Telegram Cloud Monitor (`RESTOCK_AVAILABLE` has its own
 * independent restock daemon; `SSH_BENCHMARK_COMPLETED` is app-local interactive execution).
 */
fun TelegramNotificationType.tgCloudModuleIdOrNull(): TgCloudModuleId? = when (this) {
    TelegramNotificationType.FORUM_REPLY,
    TelegramNotificationType.FORUM_MENTION,
    TelegramNotificationType.DIRECT_MESSAGE,
    -> TgCloudModuleId.INBOX

    TelegramNotificationType.RADAR_KEYWORD_HIT -> TgCloudModuleId.RADAR_KEYWORD
    TelegramNotificationType.RADAR_TRACKED_REPLY -> TgCloudModuleId.RADAR_TRACKED

    TelegramNotificationType.PROBE_OFFLINE,
    TelegramNotificationType.PROBE_RECOVERED,
    TelegramNotificationType.TRAFFIC_THRESHOLD,
    -> TgCloudModuleId.FLEET_PROBE

    TelegramNotificationType.ASSET_RENEWAL -> TgCloudModuleId.ASSET_RENEWAL
    TelegramNotificationType.OVERSEAS_PROMO -> TgCloudModuleId.OVERSEAS_PROMO
    TelegramNotificationType.COMMUNITY_ACTIVITY -> TgCloudModuleId.COMMUNITY_ACTIVITY
    TelegramNotificationType.SEEK_MAIL_OTP -> TgCloudModuleId.SEEK_MAIL_OTP

    TelegramNotificationType.RESTOCK_AVAILABLE,
    TelegramNotificationType.SSH_BENCHMARK_COMPLETED,
    -> null
}

/**
 * Per-module circuit-breaker and runtime health state reported by `anode_tg_monitord.py`.
 */
@Serializable
enum class TgCloudModuleStatus(
    val wireName: String,
    val displayName: String,
) {
    DISABLED("disabled", "未启用"),
    HEALTHY("healthy", "正常"),
    PAUSED_AUTH_EXPIRED("paused_auth_expired", "Cookie 已过期暂停"),
    PAUSED_CF_CHALLENGE("paused_cf_challenge", "触发安全验证暂停"),
    ERROR_BACKOFF("error_backoff", "异常退避中"),
    ;

    val isAuthOrChallengePaused: Boolean
        get() = this == PAUSED_AUTH_EXPIRED || this == PAUSED_CF_CHALLENGE

    val isDegraded: Boolean
        get() = this == PAUSED_AUTH_EXPIRED || this == PAUSED_CF_CHALLENGE || this == ERROR_BACKOFF

    companion object {
        fun fromWireName(raw: String?): TgCloudModuleStatus {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull {
                it.wireName.equals(clean, ignoreCase = true) ||
                    it.name.equals(clean, ignoreCase = true)
            } ?: DISABLED
        }
    }
}

/**
 * Runtime status snapshot for a single module inside `anode_tg_monitord.py`.
 */
@Immutable
@Serializable
data class TgCloudModuleRuntimeSnapshot(
    val moduleId: TgCloudModuleId,
    val status: TgCloudModuleStatus = TgCloudModuleStatus.DISABLED,
    val lastCheckedEpochMillis: Long = 0L,
    val lastHitEpochMillis: Long = 0L,
    val totalHitsCount: Long = 0L,
    val consecutiveErrors: Int = 0,
    val lastErrorMessage: String? = null,
    val totalChecksCount: Long = 0L,
)

/**
 * Persisted non-secret settings for the Telegram Cloud Monitor host.
 */
@Immutable
@Serializable
data class TgCloudHostSettings(
    val enabled: Boolean = false,
    val hostedServerId: String? = null,
    val hostedServerAlias: String = "",
    val pollingTier: TgCloudPollingTier = TgCloudPollingTier.STANDARD,
    val boundAccountUid: Long? = null,
    val boundAccountUsername: String = "",
    val useManualCookieOverride: Boolean = false,
    val seekMailCloudOtpEnabled: Boolean = false,
    val interactiveStatusCommandEnabled: Boolean = true,
    val healthState: TgCloudHealthState = TgCloudHealthState.UNCONFIGURED,
    val keepAliveModeLabel: String = "",
    val lastSyncedEpochMillis: Long = 0L,
    val lastHeartbeatEpochMillis: Long = 0L,
    val lastPulledEventEpochMillis: Long = 0L,
    val lastErrorSummary: String? = null,
    val statusCommandConflictDisabled: Boolean = false,
    val credentialUploadConsented: Boolean = false,
    val pendingRemoteSync: Boolean = false,
) {
    val isActivelyHosting: Boolean
        get() = enabled &&
            !hostedServerId.isNullOrBlank() &&
            healthState != TgCloudHealthState.UNCONFIGURED &&
            healthState != TgCloudHealthState.OFFLINE_FALLBACK

    fun normalized(): TgCloudHostSettings = copy(
        hostedServerId = hostedServerId?.trim()?.takeIf { it.isNotEmpty() },
        hostedServerAlias = hostedServerAlias.trim(),
        boundAccountUsername = boundAccountUsername.trim(),
        keepAliveModeLabel = keepAliveModeLabel.trim(),
        lastSyncedEpochMillis = lastSyncedEpochMillis.coerceAtLeast(0L),
        lastHeartbeatEpochMillis = lastHeartbeatEpochMillis.coerceAtLeast(0L),
        lastPulledEventEpochMillis = lastPulledEventEpochMillis.coerceAtLeast(0L),
        lastErrorSummary = lastErrorSummary?.trim()?.takeIf { it.isNotEmpty() },
    )
}

/**
 * Encrypted local secrets associated with Telegram Cloud Monitor (never logged in plaintext).
 */
@Immutable
@Serializable
data class TgCloudSecrets(
    val manualCookieHeader: String = "",
    val manualUserAgent: String = "",
    val outboundProxyUrl: String = "",
) {
    val hasManualCookie: Boolean
        get() = manualCookieHeader.trim().isNotEmpty()

    val hasOutboundProxy: Boolean
        get() = outboundProxyUrl.trim().isNotEmpty()

    fun normalized(): TgCloudSecrets = copy(
        manualCookieHeader = manualCookieHeader.trim(),
        manualUserAgent = manualUserAgent.trim(),
        outboundProxyUrl = outboundProxyUrl.trim(),
    )
}

/**
 * NodeSeek session authentication payload synced with `0600` permissions onto the hosted VPS.
 */
@Immutable
@Serializable
data class TgCloudNodeSeekAuthPayload(
    val cookies: Map<String, String> = emptyMap(),
    val cookieHeader: String = "",
    val userAgent: String = "",
    val boundUid: Long? = null,
    val boundUsername: String = "",
) {
    val hasCredentials: Boolean
        get() = cookieHeader.trim().isNotEmpty() || cookies.isNotEmpty()

    fun resolvedCookieHeader(): String {
        val explicit = cookieHeader.trim()
        if (explicit.isNotEmpty()) return explicit
        return cookies.entries
            .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
            .joinToString("; ") { (k, v) -> "${k.trim()}=${v.trim()}" }
    }
}

/**
 * Serializable keyword watch rule synced to the remote daemon's `RADAR_KEYWORD` module.
 */
@Immutable
@Serializable
data class TgCloudKeywordRulePayload(
    val id: Long = 0L,
    val keyword: String,
    val excludeWords: String = "",
    val categorySlug: String = "",
    val matchMode: String = "CONTAINS",
    val isEnabled: Boolean = true,
)

/**
 * Serializable tracked topic entry synced to the remote daemon's `RADAR_TRACKED` module.
 */
@Immutable
@Serializable
data class TgCloudTrackedTopicPayload(
    val topicId: Long,
    val title: String = "",
    val categoryName: String = "",
    val lastKnownFloor: Int = -1,
    val isActive: Boolean = true,
)

/**
 * Serializable Nezha v0 / v1 or Komari probe panel target synced to `FLEET_PROBE`.
 */
@Immutable
@Serializable
data class TgCloudProbePanelPayload(
    val id: String,
    val name: String,
    val baseUrl: String,
    val panelType: String = "AUTO",
    val apiToken: String = "",
    val notifyOnOffline: Boolean = true,
    val notifyOnRecovery: Boolean = false,
    val enabled: Boolean = true,
)

/**
 * Sanitized VPS asset or Domain/TLS certificate renewal target synced to `ASSET_RENEWAL`
 * (and optional probe traffic quota linkage for `FLEET_PROBE`).
 *
 * Intentionally excludes SSH passwords, private keys, management credentials, and free-form notes.
 */
@Immutable
@Serializable
data class TgCloudRenewalTargetPayload(
    val assetId: String,
    val assetName: String,
    val assetKind: String = "VPS",
    val providerName: String = "",
    val expiryDateIso: String = "",
    val remindDaysBeforeExpiry: Int = 7,
    val renewalAmountText: String = "",
    val renewalCnyText: String = "",
    val autoRenew: Boolean = false,
    val domainName: String? = null,
    val tlsHost: String? = null,
    val tlsPort: Int = 443,
    val linkedProbeKey: String? = null,
    val monthlyTrafficQuotaGb: Double? = null,
    val trafficResetDay: Int? = null,
)

/**
 * Serializable LowEndTalk quality filter preferences synced to `OVERSEAS_PROMO`.
 */
@Immutable
@Serializable
data class TgCloudOverseasFilterPayload(
    val enabled: Boolean = true,
    val excludeGenericMarketingBuzz: Boolean = true,
    val excludeNonServerServices: Boolean = true,
    val requireMinimumHostingSignal: Boolean = true,
    val blockedMerchants: Set<String> = emptySet(),
    val extraBlockedKeywords: Set<String> = emptySet(),
)

/**
 * Opt-in SeekMail OTP polling configuration synced to `SEEK_MAIL_OTP` (disabled by default).
 */
@Immutable
@Serializable
data class TgCloudSeekMailOtpPayload(
    val enabled: Boolean = false,
    val apiKey: String = "",
    val baseUrl: String = DEFAULT_BASE_URL,
) {
    val isConfigured: Boolean
        get() = enabled && apiKey.trim().isNotEmpty()

    companion object {
        const val DEFAULT_BASE_URL: String = "https://seek.li"
    }
}

/**
 * Deduplicated hit/alert event recorded by `anode_tg_monitord.py` in `events.jsonl` and pulled back
 * to the Android client for local radar/inbox state merging.
 */
@Immutable
@Serializable
data class TgCloudHitEvent(
    val id: String,
    val telegramType: TelegramNotificationType,
    val dedupKey: String,
    val title: String,
    val summary: String = "",
    val targetUrl: String = "",
    val topicId: Long = 0L,
    val targetFloor: Int = 0,
    val matchedKeyword: String = "",
    val actorName: String = "",
    val categoryName: String = "",
    val occurredAtEpochMillis: Long = 0L,
    val metadata: Map<String, String> = emptyMap(),
)

/**
 * Monotonic watermarks exchanged between the Android client and `anode_tg_monitord.py` so initial
 * deployment, config reloads, and local fallback avoid duplicate spam notifications.
 */
@Immutable
@Serializable
data class TgCloudWatermarksSnapshot(
    val lastNotifiedReplyId: Long = 0L,
    val lastNotifiedMentionId: Long = 0L,
    val lastNotifiedDmIdByPeer: Map<Long, Long> = emptyMap(),
    val lastKeywordRssPostId: Long = 0L,
    val trackedTopicMaxFloors: Map<Long, Int> = emptyMap(),
    val seenOverseasOfferIds: Set<String> = emptySet(),
    val seenActivityIds: Set<String> = emptySet(),
    val lastSeekMailId: Long = 0L,
)

/**
 * Complete configuration snapshot synchronized atomically (`0600`) onto the remote VPS daemon.
 */
@Immutable
@Serializable
data class TgCloudSyncPayload(
    val serverAlias: String = "",
    val pollingTier: TgCloudPollingTier = TgCloudPollingTier.STANDARD,
    val interactiveStatusCommandEnabled: Boolean = true,
    val outboundProxyUrl: String = "",
    val pushChannels: AlertForwardingConfig = AlertForwardingConfig(),
    val selectedTelegramTypes: Set<TelegramNotificationType> = TelegramNotificationType.DEFAULT_ENABLED,
    val nodeSeekAuth: TgCloudNodeSeekAuthPayload = TgCloudNodeSeekAuthPayload(),
    val keywordRules: List<TgCloudKeywordRulePayload> = emptyList(),
    val trackedTopics: List<TgCloudTrackedTopicPayload> = emptyList(),
    val probePanels: List<TgCloudProbePanelPayload> = emptyList(),
    val renewalTargets: List<TgCloudRenewalTargetPayload> = emptyList(),
    val overseasFilterConfig: TgCloudOverseasFilterPayload = TgCloudOverseasFilterPayload(),
    val seekMailOtpConfig: TgCloudSeekMailOtpPayload = TgCloudSeekMailOtpPayload(),
    val initialWatermarks: TgCloudWatermarksSnapshot = TgCloudWatermarksSnapshot(),
) {
    /**
     * Effective set of cloud-supported [TelegramNotificationType]s enabled by this payload.
     */
    val effectiveCloudTelegramTypes: Set<TelegramNotificationType>
        get() = selectedTelegramTypes
            .filter { it.tgCloudModuleIdOrNull() != null }
            .filter { type ->
                type != TelegramNotificationType.SEEK_MAIL_OTP || seekMailOtpConfig.isConfigured
            }
            .toSet()
}

/**
 * Remote VPS capability probe for Telegram Cloud Monitor (`~/.anode/tg_monitor/`).
 */
@Immutable
@Serializable
data class TgCloudEnvProbe(
    val python3Available: Boolean = false,
    val pythonVersion: String = "",
    val isRoot: Boolean = false,
    val hasSudoNoPasswd: Boolean = false,
    val hasSystemd: Boolean = false,
    val hasUserSystemd: Boolean = false,
    val hasCrontab: Boolean = false,
    val hasCurl: Boolean = false,
    val totalMemoryMb: Int = 0,
    val availableMemoryMb: Int = 0,
    val installedScriptVersion: Int? = null,
    val isDaemonRunning: Boolean = false,
    val keepAliveModeLabel: String = "",
    val transportLabel: String = "",
    val warningSummary: String? = null,
) {
    val recommendedKeepAliveModeLabel: String
        get() = when {
            (isRoot || hasSudoNoPasswd) && hasSystemd -> "systemd"
            hasUserSystemd -> "systemd --user"
            hasCrontab -> "cron"
            else -> "未检测到 systemd/cron"
        }
}

/**
 * Incremental runtime state, module circuit-breaker statuses, watermarks, and hit events pulled
 * from `~/.anode/tg_monitor/` on the hosted VPS.
 */
@Immutable
@Serializable
data class TgCloudPulledSnapshot(
    val daemonRunning: Boolean = false,
    val keepAliveModeLabel: String = "",
    val scriptVersion: Int = 0,
    val daemonPid: Long? = null,
    val startedAtEpochMillis: Long = 0L,
    val lastHeartbeatEpochMillis: Long = 0L,
    val statusCommandConflictDisabled: Boolean = false,
    val moduleSnapshots: Map<TgCloudModuleId, TgCloudModuleRuntimeSnapshot> = emptyMap(),
    val watermarks: TgCloudWatermarksSnapshot = TgCloudWatermarksSnapshot(),
    val events: List<TgCloudHitEvent> = emptyList(),
    val serverNowEpochMillis: Long = 0L,
)

/**
 * Result of a remote Telegram Cloud Monitor host reachability and daemon liveness check.
 */
@Immutable
@Serializable
data class TgCloudHealthCheckResult(
    val reachable: Boolean,
    val daemonRunning: Boolean,
    val keepAliveModeLabel: String = "",
    val lastHeartbeatEpochMillis: Long = 0L,
    val pulledSnapshot: TgCloudPulledSnapshot? = null,
    val errorSummary: String? = null,
) {
    val isHealthy: Boolean
        get() = reachable && daemonRunning
}

/**
 * Domain execution port abstracting SSH & Nezha/Komari panel terminal operations for
 * `~/.anode/tg_monitor/anode_tg_monitord.py`.
 */
interface TgCloudExecutionPort {
    val isAvailable: Boolean
        get() = true

    suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe>

    suspend fun deployOrUpgrade(
        serverId: String,
        payload: TgCloudSyncPayload,
    ): Result<TgCloudEnvProbe>

    suspend fun pushConfigAndReload(
        serverId: String,
        payload: TgCloudSyncPayload,
    ): Result<Unit>

    suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long = 0L,
    ): Result<TgCloudPulledSnapshot>

    suspend fun checkHealth(
        serverId: String,
        afterEpochMillis: Long = 0L,
    ): Result<TgCloudHealthCheckResult> =
        pullStateAndEvents(serverId = serverId, afterEpochMillis = afterEpochMillis).map { pulled ->
            val heartbeatAgeMs = if (
                pulled.daemonRunning &&
                pulled.serverNowEpochMillis > 0L &&
                pulled.lastHeartbeatEpochMillis > 0L
            ) {
                pulled.serverNowEpochMillis - pulled.lastHeartbeatEpochMillis
            } else {
                0L
            }
            val heartbeatStale = heartbeatAgeMs > HUNG_DAEMON_HEARTBEAT_STALE_MILLIS
            val effectiveRunning = pulled.daemonRunning && !heartbeatStale
            val errorMsg = when {
                !pulled.daemonRunning -> "远端 Telegram 云托管守护进程未在运行"
                heartbeatStale -> {
                    val staleMinutes = (heartbeatAgeMs / 60_000L).coerceAtLeast(1L)
                    "远端 Telegram 云托管守护进程心跳已停滞约 $staleMinutes 分钟（疑似假死或卡死），建议在云端同步或重启守护"
                }
                else -> null
            }
            TgCloudHealthCheckResult(
                reachable = true,
                daemonRunning = effectiveRunning,
                keepAliveModeLabel = pulled.keepAliveModeLabel,
                lastHeartbeatEpochMillis = pulled.lastHeartbeatEpochMillis,
                pulledSnapshot = pulled,
                errorSummary = errorMsg,
            )
        }

    suspend fun sendRemoteTestPush(
        serverId: String,
        payload: TgCloudSyncPayload,
    ): Result<Unit>

    suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        payload: TgCloudSyncPayload,
    ): Result<TgCloudEnvProbe>

    suspend fun uninstallAndWipe(serverId: String): Result<Unit>

    companion object {
        const val HUNG_DAEMON_HEARTBEAT_STALE_MILLIS: Long = 10L * 60_000L
    }
}

/**
 * Safe no-op default used when no remote VPS Telegram Cloud execution adapter is attached.
 */
object NoOpTgCloudExecutionPort : TgCloudExecutionPort {
    override val isAvailable: Boolean = false

    private fun unsupported(): Result<Nothing> =
        Result.failure(UnsupportedOperationException("Telegram 云托管执行端口未接入"))

    override suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe> = unsupported()

    override suspend fun deployOrUpgrade(
        serverId: String,
        payload: TgCloudSyncPayload,
    ): Result<TgCloudEnvProbe> = unsupported()

    override suspend fun pushConfigAndReload(
        serverId: String,
        payload: TgCloudSyncPayload,
    ): Result<Unit> = unsupported()

    override suspend fun pullStateAndEvents(
        serverId: String,
        afterEpochMillis: Long,
    ): Result<TgCloudPulledSnapshot> = unsupported()

    override suspend fun sendRemoteTestPush(
        serverId: String,
        payload: TgCloudSyncPayload,
    ): Result<Unit> = unsupported()

    override suspend fun migrateHost(
        fromServerId: String?,
        toServerId: String,
        payload: TgCloudSyncPayload,
    ): Result<TgCloudEnvProbe> = unsupported()

    override suspend fun uninstallAndWipe(serverId: String): Result<Unit> = unsupported()
}

/**
 * Observable UI and coordination state exposed by [TgCloudCoordinatorContract].
 */
@Immutable
data class TgCloudCoordinatorState(
    val settings: TgCloudHostSettings = TgCloudHostSettings(),
    val secrets: TgCloudSecrets = TgCloudSecrets(),
    val moduleSnapshots: Map<TgCloudModuleId, TgCloudModuleRuntimeSnapshot> = emptyMap(),
    val lastPulledSnapshot: TgCloudPulledSnapshot? = null,
    val lastEnvProbe: TgCloudEnvProbe? = null,
    val isProbing: Boolean = false,
    val isDeploying: Boolean = false,
    val isSyncing: Boolean = false,
    val isCheckingHealth: Boolean = false,
    val isTestingPush: Boolean = false,
    val isMigrating: Boolean = false,
    val isUninstalling: Boolean = false,
    val lastCheckedHealthAtEpochMillis: Long = 0L,
    val linkedProbeKey: String? = null,
    val linkedProbeOnline: Boolean? = null,
    val isExecutionPortAvailable: Boolean = false,
) {
    val isBusy: Boolean
        get() = isProbing ||
            isDeploying ||
            isSyncing ||
            isCheckingHealth ||
            isTestingPush ||
            isMigrating ||
            isUninstalling

    val hasDegradedModule: Boolean
        get() = moduleSnapshots.values.any { it.status.isDegraded }

    val pausedAuthOrChallengeModules: List<TgCloudModuleRuntimeSnapshot>
        get() = moduleSnapshots.values.filter { it.status.isAuthOrChallengePaused }
}

/**
 * Coordinator contract bridging settings, encrypted secrets, local worker suppression/fallback,
 * and remote VPS daemon deployment/sync/health checks.
 */
interface TgCloudCoordinatorContract {
    val stateFlow: StateFlow<TgCloudCoordinatorState>

    /**
     * Returns `true` when [type] is currently hosted and healthy on the remote VPS daemon, so
     * local Android background workers can yield without duplicating Telegram alerts.
     *
     * Automatically returns `false` when the host is disabled/offline-fallback or when the
     * module owning [type] is paused due to expired Cookie / Cloudflare challenge.
     */
    fun isTypeActivelyCloudHosted(type: TelegramNotificationType): Boolean

    suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe>

    suspend fun updateSettings(
        transform: (TgCloudHostSettings) -> TgCloudHostSettings,
    ): TgCloudHostSettings

    suspend fun updateSecrets(
        transform: (TgCloudSecrets) -> TgCloudSecrets,
    ): TgCloudSecrets

    suspend fun sendRemoteTestPush(
        serverId: String? = null,
        outboundProxyUrlOverride: String? = null,
    ): Result<Unit>

    suspend fun deployAndEnable(
        serverId: String,
        pollingTier: TgCloudPollingTier? = null,
        useManualCookieOverride: Boolean? = null,
        seekMailCloudOtpEnabled: Boolean? = null,
        interactiveStatusCommandEnabled: Boolean? = null,
        credentialUploadConsented: Boolean = true,
    ): Result<TgCloudEnvProbe>

    suspend fun syncNow(): Result<Unit>

    suspend fun checkHealthNow(force: Boolean = false): Result<TgCloudHealthCheckResult>

    suspend fun migrateHost(toServerId: String): Result<TgCloudEnvProbe>

    suspend fun uninstallAndDisable(
        forceLocalUnbindOnRemoteError: Boolean = false,
    ): Result<Unit>

    fun onAppForegrounded()
}

/**
 * Safe no-op coordinator default for previews, fakes, and non-wired [com.nodeseek.app.di.AppContainer] instances.
 */
object NoOpTgCloudCoordinator : TgCloudCoordinatorContract {
    private val _stateFlow = MutableStateFlow(TgCloudCoordinatorState())
    override val stateFlow: StateFlow<TgCloudCoordinatorState> = _stateFlow.asStateFlow()

    override fun isTypeActivelyCloudHosted(type: TelegramNotificationType): Boolean = false

    private fun unsupported(): Result<Nothing> =
        Result.failure(UnsupportedOperationException("Telegram 云托管协调器未接入"))

    override suspend fun probeEnvironment(serverId: String): Result<TgCloudEnvProbe> = unsupported()

    override suspend fun updateSettings(
        transform: (TgCloudHostSettings) -> TgCloudHostSettings,
    ): TgCloudHostSettings = transform(TgCloudHostSettings()).normalized()

    override suspend fun updateSecrets(
        transform: (TgCloudSecrets) -> TgCloudSecrets,
    ): TgCloudSecrets = transform(TgCloudSecrets()).normalized()

    override suspend fun sendRemoteTestPush(
        serverId: String?,
        outboundProxyUrlOverride: String?,
    ): Result<Unit> = unsupported()

    override suspend fun deployAndEnable(
        serverId: String,
        pollingTier: TgCloudPollingTier?,
        useManualCookieOverride: Boolean?,
        seekMailCloudOtpEnabled: Boolean?,
        interactiveStatusCommandEnabled: Boolean?,
        credentialUploadConsented: Boolean,
    ): Result<TgCloudEnvProbe> = unsupported()

    override suspend fun syncNow(): Result<Unit> = unsupported()

    override suspend fun checkHealthNow(force: Boolean): Result<TgCloudHealthCheckResult> = unsupported()

    override suspend fun migrateHost(toServerId: String): Result<TgCloudEnvProbe> = unsupported()

    override suspend fun uninstallAndDisable(
        forceLocalUnbindOnRemoteError: Boolean,
    ): Result<Unit> = unsupported()

    override fun onAppForegrounded() = Unit
}
