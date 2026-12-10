package com.nodeseek.app.domain.restock

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/**
 * Supported VPS / merchant storefront panel types detected automatically or selected by user.
 */
@Serializable
enum class MerchantPanelType(val displayName: String) {
    WHMCS("WHMCS"),
    SOLUSVM("SolusVM"),
    HOSTBILL("HostBill"),
    VIRTFUSION("VirtFusion"),
    GENERIC("通用商城"),
}

/**
 * Current stock availability state for a monitored VPS / flash-sale product.
 */
@Serializable
enum class RestockStockStatus(val displayName: String) {
    UNKNOWN("待检测"),
    OUT_OF_STOCK("缺货蹲守中"),
    IN_STOCK("有货可抢"),
    CHECK_ERROR("检测异常"),
}

/**
 * A monitored VPS product or flash-sale order URL.
 */
@Immutable
@Serializable
data class RestockWatchItem(
    val id: String,
    val title: String,
    val rawUrl: String,
    val resolvedOrderUrl: String,
    val panelType: MerchantPanelType = MerchantPanelType.GENERIC,
    val priceHint: String = "",
    val customInStockKeyword: String = "",
    val customOutOfStockKeyword: String = "",
    val pollIntervalMinutes: Int = DEFAULT_POLL_INTERVAL_MINUTES,
    val isEnabled: Boolean = true,
    val stockStatus: RestockStockStatus = RestockStockStatus.UNKNOWN,
    val lastCheckedEpochMillis: Long = 0L,
    val lastRestockedEpochMillis: Long = 0L,
    val consecutiveErrors: Int = 0,
    val lastErrorMessage: String? = null,
    val lastEvidenceSummary: String = "",
    val sourceTopicId: Long? = null,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
    val alertWaveArmed: Boolean = (stockStatus == RestockStockStatus.OUT_OF_STOCK),
    val pollIntervalSeconds: Int = pollIntervalMinutes.coerceAtLeast(MIN_POLL_INTERVAL_MINUTES) * 60,
    val targetModifiedAtEpochMillis: Long = 0L,
) {
    val name: String
        get() = title

    /**
     * Resolved polling interval in seconds, safely migrating legacy records where
     * `pollIntervalSeconds == 0` into `(pollIntervalMinutes.coerceAtLeast(1)) * 60`.
     */
    val effectivePollIntervalSeconds: Int
        get() {
            val raw = if (pollIntervalSeconds > 0) {
                pollIntervalSeconds
            } else {
                pollIntervalMinutes.coerceAtLeast(MIN_POLL_INTERVAL_MINUTES) * 60
            }
            return clampPollIntervalSeconds(raw, allowSubMinute = true)
        }

    /**
     * Normalizes [pollIntervalSeconds] and keeps legacy [pollIntervalMinutes] synchronized.
     */
    fun normalizedPollInterval(allowSubMinute: Boolean = true): RestockWatchItem {
        val rawSeconds = if (pollIntervalSeconds > 0) {
            pollIntervalSeconds
        } else {
            pollIntervalMinutes.coerceAtLeast(MIN_POLL_INTERVAL_MINUTES) * 60
        }
        val clampedSeconds = clampPollIntervalSeconds(rawSeconds, allowSubMinute = allowSubMinute)
        val syncedMinutes = minutesFromSeconds(clampedSeconds)
        return if (pollIntervalSeconds == clampedSeconds && pollIntervalMinutes == syncedMinutes) {
            this
        } else {
            copy(
                pollIntervalSeconds = clampedSeconds,
                pollIntervalMinutes = syncedMinutes,
            )
        }
    }

    companion object {
        const val MIN_POLL_INTERVAL_MINUTES = 1
        const val MAX_POLL_INTERVAL_MINUTES = 60
        const val DEFAULT_POLL_INTERVAL_MINUTES = 2

        const val MIN_CLOUD_POLL_INTERVAL_SECONDS = 30
        const val MIN_LOCAL_POLL_INTERVAL_SECONDS = 60
        const val MAX_POLL_INTERVAL_SECONDS = 3600
        const val DEFAULT_CLOUD_POLL_INTERVAL_SECONDS = 60
        const val DEFAULT_LOCAL_POLL_INTERVAL_SECONDS = 120

        fun clampPollInterval(minutes: Int): Int =
            minutes.coerceIn(MIN_POLL_INTERVAL_MINUTES, MAX_POLL_INTERVAL_MINUTES)

        fun clampPollIntervalSeconds(
            seconds: Int,
            allowSubMinute: Boolean = true,
        ): Int {
            val minSeconds = if (allowSubMinute) {
                MIN_CLOUD_POLL_INTERVAL_SECONDS
            } else {
                MIN_LOCAL_POLL_INTERVAL_SECONDS
            }
            return seconds.coerceIn(minSeconds, MAX_POLL_INTERVAL_SECONDS)
        }

        fun minutesFromSeconds(seconds: Int): Int {
            val safeSeconds = seconds.coerceAtLeast(1)
            val roundedUpMinutes = (safeSeconds + 59) / 60
            return clampPollInterval(roundedUpMinutes)
        }
    }
}

/**
 * History entry recording a deduplicated `OUT_OF_STOCK -> IN_STOCK` restock wave transition.
 */
@Immutable
@Serializable
data class RestockEventRecord(
    val id: String,
    val watchItemId: String,
    val watchTitle: String,
    val resolvedOrderUrl: String,
    val panelType: MerchantPanelType = MerchantPanelType.GENERIC,
    val priceHint: String = "",
    val previousStatus: RestockStockStatus = RestockStockStatus.OUT_OF_STOCK,
    val detectedStatus: RestockStockStatus = RestockStockStatus.IN_STOCK,
    val evidenceSummary: String = "",
    val detectedAtEpochMillis: Long = System.currentTimeMillis(),
    val isRead: Boolean = false,
    val sourceTopicId: Long? = null,
)

@Immutable
data class FlareSolverrPingResult(
    val ok: Boolean,
    val detail: String = "",
)

/**
 * Self-hosted FlareSolverr endpoint used to auto-solve Cloudflare challenges on
 * monitored merchant pages. The app acts as a pure client: solved HTML comes back
 * from the service, so `cf_clearance` UA/IP binding never applies on-device.
 */
@Immutable
@Serializable
data class FlareSolverrConfig(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val maxTimeoutMillis: Int = DEFAULT_MAX_TIMEOUT_MILLIS,
) {
    val isConfigured: Boolean
        get() = enabled && normalizedBaseUrl.isNotBlank()

    /**
     * Trims whitespace, rejects non-http(s) schemes and whitespace/control characters,
     * guarantees an `http://` or `https://` scheme, and strips trailing slashes and a
     * trailing `/v1` path segment so pasting `http://host:8191/v1` never double-appends `/v1/v1`.
     */
    val normalizedBaseUrl: String
        get() {
            val trimmed = baseUrl.trim()
            if (trimmed.isBlank()) return ""
            if (trimmed.any { it.isWhitespace() || it.code < 0x20 }) return ""

            val hasHttpScheme = trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            if (!hasHttpScheme) {
                // Reject explicit non-http(s) schemes like ftp://, file://, javascript:, data:
                // while preserving bare host:port (e.g. 127.0.0.1:8191, localhost:8191, [::1]:8191).
                if (NON_HTTP_SCHEME_REGEX.containsMatchIn(trimmed)) return ""
            }

            val withScheme = if (hasHttpScheme) trimmed else "http://$trimmed"
            val schemeIdx = withScheme.indexOf("://")
            if (schemeIdx < 0) return ""
            val afterScheme = withScheme.substring(schemeIdx + 3)
            if (afterScheme.isBlank() || afterScheme.startsWith("/")) return ""

            var cleaned = withScheme.trimEnd('/')
            val pathStart = cleaned.indexOf('/', startIndex = schemeIdx + 3)
            if (pathStart > schemeIdx + 3) {
                val pathPart = cleaned.substring(pathStart)
                if (pathPart.equals("/v1", ignoreCase = true) ||
                    pathPart.endsWith("/v1", ignoreCase = true)
                ) {
                    cleaned = cleaned.dropLast(3).trimEnd('/')
                }
            }
            return cleaned
        }

    fun normalized(): FlareSolverrConfig = copy(
        baseUrl = normalizedBaseUrl,
        maxTimeoutMillis = maxTimeoutMillis.coerceIn(MIN_MAX_TIMEOUT_MILLIS, MAX_MAX_TIMEOUT_MILLIS),
    )

    companion object {
        const val MIN_MAX_TIMEOUT_MILLIS = 15_000
        const val MAX_MAX_TIMEOUT_MILLIS = 120_000
        const val DEFAULT_MAX_TIMEOUT_MILLIS = 60_000
        private val NON_HTTP_SCHEME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:(?://|(?!\d))""")
    }
}

/**
 * Optional periodic alive heartbeat summary pushed by the remote VPS restock daemon.
 */
@Serializable
enum class CloudHeartbeatDigestMode(val displayName: String) {
    OFF("关闭"),
    DAILY("每日存活日报"),
    WEEKLY("每周存活周报"),
}

/**
 * Cloudflare challenge solving mode used by the remote VPS restock daemon.
 */
@Serializable
enum class CloudFlareSolverrMode(val displayName: String) {
    DISABLED("不启用"),
    LOOPBACK_127_0_0_1("本机回环 127.0.0.1:8191"),
    CUSTOM_URL("外部 FlareSolverr 地址"),
}

/**
 * Live health and sync lifecycle state of the VPS cloud-hosted restock daemon.
 */
@Serializable
enum class CloudHostHealthState(val displayName: String) {
    UNCONFIGURED("未配置"),
    HEALTHY("云端运行中"),
    SYNC_PENDING("规则待同步"),
    OFFLINE_FALLBACK("失联·本机兜底"),
    DEPLOYING("部署中"),
}

/**
 * Persistent configuration and last-observed health metadata for VPS cloud-hosted restock monitoring.
 *
 * Push override credentials are NEVER stored here; they live exclusively in Keystore-encrypted
 * `restock_remote_push_override.json` (and encrypted v2 backups).
 */
@Immutable
@Serializable
data class CloudRestockHostSettings(
    val enabled: Boolean = false,
    val hostedServerId: String? = null,
    val hostedServerAliasSnapshot: String = "",
    val keepAliveModeLabel: String = "",
    val flareSolverrMode: CloudFlareSolverrMode = CloudFlareSolverrMode.LOOPBACK_127_0_0_1,
    val customFlareSolverrUrl: String = "",
    val flareSolverrTimeoutMillis: Int = FlareSolverrConfig.DEFAULT_MAX_TIMEOUT_MILLIS,
    val usePushChannelOverride: Boolean = false,
    val pushCredentialUploadConsented: Boolean = false,
    val heartbeatDigestMode: CloudHeartbeatDigestMode = CloudHeartbeatDigestMode.OFF,
    val pendingRemoteSync: Boolean = false,
    val lastSyncedEpochMillis: Long = 0L,
    val lastRemoteHeartbeatEpochMillis: Long = 0L,
    val healthState: CloudHostHealthState = CloudHostHealthState.UNCONFIGURED,
    val lastErrorSummary: String? = null,
    val lastPulledEventEpochMillis: Long = 0L,
) {
    /**
     * When `true`, the hosted VPS daemon owns polling and local Android WorkManager / foreground
     * HTTP loops automatically yield to avoid duplicate checks and battery drain.
     */
    val shouldPauseLocalPolling: Boolean
        get() = enabled &&
            !hostedServerId.isNullOrBlank() &&
            healthState != CloudHostHealthState.UNCONFIGURED &&
            healthState != CloudHostHealthState.OFFLINE_FALLBACK

    /**
     * Effective FlareSolverr base URL sent to the remote daemon based on [flareSolverrMode].
     */
    val effectiveFlareSolverrUrl: String
        get() = when (flareSolverrMode) {
            CloudFlareSolverrMode.DISABLED -> ""
            CloudFlareSolverrMode.LOOPBACK_127_0_0_1 -> DEFAULT_LOOPBACK_FLARESOLVERR_URL
            CloudFlareSolverrMode.CUSTOM_URL -> FlareSolverrConfig(
                enabled = true,
                baseUrl = customFlareSolverrUrl,
                maxTimeoutMillis = flareSolverrTimeoutMillis,
            ).normalizedBaseUrl
        }

    fun normalized(): CloudRestockHostSettings = copy(
        hostedServerId = hostedServerId?.trim()?.takeIf { it.isNotEmpty() },
        hostedServerAliasSnapshot = hostedServerAliasSnapshot.trim(),
        keepAliveModeLabel = keepAliveModeLabel.trim(),
        customFlareSolverrUrl = FlareSolverrConfig(
            enabled = true,
            baseUrl = customFlareSolverrUrl,
            maxTimeoutMillis = flareSolverrTimeoutMillis,
        ).normalizedBaseUrl,
        flareSolverrTimeoutMillis = flareSolverrTimeoutMillis.coerceIn(
            FlareSolverrConfig.MIN_MAX_TIMEOUT_MILLIS,
            FlareSolverrConfig.MAX_MAX_TIMEOUT_MILLIS,
        ),
        lastSyncedEpochMillis = lastSyncedEpochMillis.coerceAtLeast(0L),
        lastRemoteHeartbeatEpochMillis = lastRemoteHeartbeatEpochMillis.coerceAtLeast(0L),
        lastErrorSummary = lastErrorSummary?.trim()?.takeIf { it.isNotEmpty() },
        lastPulledEventEpochMillis = lastPulledEventEpochMillis.coerceAtLeast(0L),
    )

    companion object {
        const val DEFAULT_LOOPBACK_FLARESOLVERR_URL = "http://127.0.0.1:8191"
    }
}

/**
 * Per-watch runtime status snapshot pulled from a remote VPS restock daemon.
 */
@Immutable
@Serializable
data class RemoteWatchStatusSnapshot(
    val watchId: String,
    val stockStatus: RestockStockStatus = RestockStockStatus.UNKNOWN,
    val alertWaveArmed: Boolean = false,
    val lastCheckedEpochMillis: Long = 0L,
    val lastRestockedEpochMillis: Long = 0L,
    val consecutiveErrors: Int = 0,
    val lastErrorMessage: String? = null,
    val lastEvidenceSummary: String = "",
    val detectedTitle: String? = null,
    val detectedPriceHint: String? = null,
    val panelType: MerchantPanelType? = null,
)

/**
 * Summary returned by [RestockRepository.mergeRemoteSnapshot].
 */
@Immutable
data class RemoteSnapshotMergeResult(
    val updatedWatchCount: Int = 0,
    val newlyAddedEvents: List<RestockEventRecord> = emptyList(),
)

/**
 * Global monitor and WorkManager background polling configuration.
 */
@Immutable
@Serializable
data class RestockMonitorSettings(
    val isMonitorEnabled: Boolean = true,
    val defaultPollIntervalMinutes: Int = RestockWatchItem.DEFAULT_POLL_INTERVAL_MINUTES,
    val backgroundIntervalMinutes: Int = MIN_BACKGROUND_INTERVAL_MINUTES,
    val wifiOnlyInBackground: Boolean = false,
    val requireBatteryNotLowInBackground: Boolean = false,
    val urgentNotificationsEnabled: Boolean = true,
    val flareSolverr: FlareSolverrConfig = FlareSolverrConfig(),
    val cloudHost: CloudRestockHostSettings = CloudRestockHostSettings(),
) {
    val isCloudHostingHandlingPolling: Boolean
        get() = cloudHost.shouldPauseLocalPolling

    fun normalized(): RestockMonitorSettings = copy(
        defaultPollIntervalMinutes = RestockWatchItem.clampPollInterval(defaultPollIntervalMinutes),
        backgroundIntervalMinutes = backgroundIntervalMinutes.coerceIn(
            MIN_BACKGROUND_INTERVAL_MINUTES,
            MAX_BACKGROUND_INTERVAL_MINUTES,
        ),
        flareSolverr = flareSolverr.normalized(),
        cloudHost = cloudHost.normalized(),
    )

    companion object {
        const val MIN_BACKGROUND_INTERVAL_MINUTES = 15
        const val MAX_BACKGROUND_INTERVAL_MINUTES = 180
    }
}

/**
 * Result of probing and analyzing a single product/order page.
 */
@Immutable
data class StockAnalysisResult(
    val rawUrl: String,
    val resolvedOrderUrl: String,
    val finalUrl: String,
    val httpStatusCode: Int = 0,
    val panelType: MerchantPanelType = MerchantPanelType.GENERIC,
    val stockStatus: RestockStockStatus = RestockStockStatus.UNKNOWN,
    val detectedTitle: String = "",
    val detectedPriceHint: String = "",
    val matchedSignal: String = "",
    val errorMessage: String? = null,
    val isTransientNetworkError: Boolean = false,
    val usedFlareSolverr: Boolean = false,
    val checkedAtEpochMillis: Long = System.currentTimeMillis(),
)

/**
 * Candidate VPS merchant / cart / affiliate link discovered inside a NodeSeek post or comment.
 */
@Immutable
data class DetectedMerchantLink(
    val rawUrl: String,
    val resolvedUrl: String,
    val anchorText: String = "",
    val panelType: MerchantPanelType = MerchantPanelType.GENERIC,
    val host: String = "",
    val confidence: Int = 0,
)

/**
 * Draft payload submitted by UI forms (quick-add bar or reusable bottom sheet).
 */
@Immutable
data class RestockWatchDraft(
    val rawUrl: String,
    val title: String = "",
    val panelType: MerchantPanelType? = null,
    val priceHint: String = "",
    val customInStockKeyword: String = "",
    val customOutOfStockKeyword: String = "",
    val pollIntervalMinutes: Int = RestockWatchItem.DEFAULT_POLL_INTERVAL_MINUTES,
    val isEnabled: Boolean = true,
    val sourceTopicId: Long? = null,
    val initialStockStatus: RestockStockStatus = RestockStockStatus.UNKNOWN,
    val initialEvidenceSummary: String = "",
    val editingId: String? = null,
    val pollIntervalSeconds: Int = pollIntervalMinutes.coerceAtLeast(RestockWatchItem.MIN_POLL_INTERVAL_MINUTES) * 60,
    val hasFreshProbe: Boolean = false,
    val initialErrorMessage: String? = null,
) {
    val effectivePollIntervalSeconds: Int
        get() {
            val raw = if (pollIntervalSeconds > 0) {
                pollIntervalSeconds
            } else {
                pollIntervalMinutes.coerceAtLeast(RestockWatchItem.MIN_POLL_INTERVAL_MINUTES) * 60
            }
            return RestockWatchItem.clampPollIntervalSeconds(raw, allowSubMinute = true)
        }
}

/**
 * Live runtime status of the foreground/background restock monitor loop.
 */
@Immutable
data class RestockRuntimeStatus(
    val isRunningInForeground: Boolean = true,
    val isCheckingNow: Boolean = false,
    val checkingItemIds: Set<String> = emptySet(),
    val lastCheckEpochMillis: Long = 0L,
    val lastErrorSummary: String? = null,
)

/**
 * Outcome returned by [RestockMonitorController.runBackgroundPollPass] for WorkManager mapping.
 */
sealed interface RestockBackgroundPollOutcome {
    data class Completed(
        val checkedCount: Int = 0,
        val restockedCount: Int = 0,
        val errorCount: Int = 0,
        val errorSummary: String? = null,
    ) : RestockBackgroundPollOutcome

    data class Retry(
        val reason: String,
    ) : RestockBackgroundPollOutcome

    data class Skipped(
        val reason: SkipReason,
    ) : RestockBackgroundPollOutcome {
        enum class SkipReason {
            DISABLED,
            NO_ENABLED_WATCHES,
            UNMETERED_NETWORK_REQUIRED,
            CLOUD_HOSTED_ACTIVE,
        }
    }
}
