package com.nodeseek.app.data.remote

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.nodeseek.app.data.activity.ActivityWorkScheduler
import com.nodeseek.app.data.fleet.FleetWorkScheduler
import com.nodeseek.app.data.overseas.OverseasPromoWorkScheduler
import com.nodeseek.app.data.radar.AppContainerHost
import com.nodeseek.app.data.radar.RadarWorkScheduler
import com.nodeseek.app.data.restock.RestockWorkScheduler
import com.nodeseek.app.data.tgcloud.TgCloudCoordinator
import com.nodeseek.app.di.AppContainer
import com.nodeseek.app.domain.alerts.AlertErrorSanitizer
import com.nodeseek.app.domain.radar.RadarPollingSettings
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.RemoteHostHealthCheckResult
import com.nodeseek.app.domain.tgcloud.TgCloudHealthCheckResult
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudHostSettings
import com.nodeseek.app.notifications.PulseNotificationDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

enum class CloudHostDaemonKind(val displayName: String) {
    TG_CLOUD("Telegram 7×24 云端守护"),
    RESTOCK_CLOUD("VPS 补货云端托管"),
}

/**
 * Persistent wave deduplication store (`filesDir/cloud_host_offline_waves.json`) ensuring
 * [CloudHostHealthWorker] notifies at most once per `(daemonKind, hostedServerId)` offline wave
 * across 4-hour background wakeups and process restarts, and resets cleanly once the host recovers.
 */
class CloudHostOfflineWaveStore(
    private val storeFile: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    @Volatile
    private var loaded: Boolean = false
    private var snapshot: PersistedWaveSnapshot = PersistedWaveSnapshot()

    @Serializable
    private data class PersistedWaveSnapshot(
        val notifiedServerIdByDaemon: Map<String, String> = emptyMap(),
    )

    suspend fun getNotifiedServerId(kind: CloudHostDaemonKind): String? = mutex.withLock {
        ensureLoadedLocked()
        snapshot.notifiedServerIdByDaemon[kind.name]?.trim()?.takeIf { it.isNotEmpty() }
    }

    suspend fun markNotified(kind: CloudHostDaemonKind, serverId: String) = mutex.withLock {
        val cleanId = serverId.trim()
        if (cleanId.isEmpty()) return@withLock
        ensureLoadedLocked()
        if (snapshot.notifiedServerIdByDaemon[kind.name] == cleanId) return@withLock
        val updated = snapshot.copy(
            notifiedServerIdByDaemon = snapshot.notifiedServerIdByDaemon + (kind.name to cleanId),
        )
        writeLocked(updated)
    }

    suspend fun clear(kind: CloudHostDaemonKind) = mutex.withLock {
        ensureLoadedLocked()
        if (!snapshot.notifiedServerIdByDaemon.containsKey(kind.name)) return@withLock
        val updated = snapshot.copy(
            notifiedServerIdByDaemon = snapshot.notifiedServerIdByDaemon - kind.name,
        )
        writeLocked(updated)
    }

    private suspend fun ensureLoadedLocked() {
        if (loaded) return
        snapshot = withContext(ioDispatcher) {
            if (!storeFile.isFile) return@withContext PersistedWaveSnapshot()
            val raw = runCatching { storeFile.readText(Charsets.UTF_8) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: return@withContext PersistedWaveSnapshot()
            runCatching { json.decodeFromString<PersistedWaveSnapshot>(raw) }
                .getOrDefault(PersistedWaveSnapshot())
        }
        loaded = true
    }

    private suspend fun writeLocked(next: PersistedWaveSnapshot) {
        withContext(ioDispatcher) {
            storeFile.parentFile?.mkdirs()
            val bytes = json.encodeToString(next).toByteArray(Charsets.UTF_8)
            val tmpFile = File(storeFile.parentFile, "${storeFile.name}.tmp")
            FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                runCatching { fos.fd.sync() }
            }
            if (!tmpFile.renameTo(storeFile)) {
                FileOutputStream(storeFile).use { fos ->
                    fos.write(bytes)
                    runCatching { fos.fd.sync() }
                }
                tmpFile.delete()
            }
        }
        snapshot = next
        loaded = true
    }

    companion object {
        const val STORE_FILE_NAME: String = "cloud_host_offline_waves.json"

        fun forContext(context: Context): CloudHostOfflineWaveStore {
            val appContext = context.applicationContext ?: context
            return CloudHostOfflineWaveStore(
                storeFile = File(appContext.filesDir, STORE_FILE_NAME),
            )
        }
    }
}

interface CloudHostHealthNotificationSink {
    fun postOfflineFallbackNotification(
        notificationId: Int,
        title: String,
        summaryLine: String,
        bigText: String,
        openTelegramBotSettings: Boolean,
    )

    fun cancelOfflineFallbackNotification(notificationId: Int)
}

internal class DispatcherCloudHostNotificationSink(
    private val dispatcher: PulseNotificationDispatcher,
) : CloudHostHealthNotificationSink {
    override fun postOfflineFallbackNotification(
        notificationId: Int,
        title: String,
        summaryLine: String,
        bigText: String,
        openTelegramBotSettings: Boolean,
    ) {
        dispatcher.postCloudHostOfflineFallbackNotification(
            notificationId = notificationId,
            title = title,
            summaryLine = summaryLine,
            bigText = bigText,
            openTelegramBotSettings = openTelegramBotSettings,
        )
    }

    override fun cancelOfflineFallbackNotification(notificationId: Int) {
        dispatcher.cancelCloudHostOfflineFallbackNotification(notificationId)
    }
}

/**
 * Injectable collaborator bundle executed by [CloudHostHealthRunner] / [CloudHostHealthWorker].
 */
data class CloudHostHealthDependencies(
    val ensureHydrated: suspend () -> Unit = {},
    val tgCloudSettingsProvider: suspend () -> TgCloudHostSettings = { TgCloudHostSettings() },
    val tgCloudHealthChecker: suspend () -> Result<TgCloudHealthCheckResult> = {
        Result.failure(UnsupportedOperationException("Telegram 云托管探活未接入"))
    },
    val restockCloudSettingsProvider: suspend () -> CloudRestockHostSettings = { CloudRestockHostSettings() },
    val restockCloudHealthChecker: suspend () -> Result<RemoteHostHealthCheckResult>? = { null },
    val syncLocalFallbackSchedulers: suspend () -> Unit = {},
    val notificationSink: CloudHostHealthNotificationSink? = null,
    val waveStore: CloudHostOfflineWaveStore? = null,
    val cancelPeriodicScheduleIfBothDisabled: () -> Unit = {},
)

data class CloudHostHealthRunSummary(
    val tgCloudChecked: Boolean = false,
    val tgCloudHealthy: Boolean? = null,
    val tgCloudEnteredOfflineFallback: Boolean = false,
    val restockCloudChecked: Boolean = false,
    val restockCloudHealthy: Boolean? = null,
    val restockCloudEnteredOfflineFallback: Boolean = false,
    val notificationsDispatchedCount: Int = 0,
    val localFallbackResynced: Boolean = false,
    val selfCancelledBecauseDisabled: Boolean = false,
)

/**
 * Shared background health-check engine that probes whichever cloud-hosted daemons
 * (`TgCloudCoordinator` and/or `RemoteRestockCoordinator`) are currently enabled,
 * guarantees local WorkManager fallback schedulers are synchronously re-synced before returning,
 * and dispatches wave-deduplicated local notifications via [PulseNotificationDispatcher].
 */
class CloudHostHealthRunner(
    private val dependencies: CloudHostHealthDependencies,
) {
    private data class NewlyOfflineDaemon(
        val kind: CloudHostDaemonKind,
        val serverId: String,
        val serverAlias: String,
        val reason: String,
    )

    suspend fun runOnce(): CloudHostHealthRunSummary {
        try {
            dependencies.ensureHydrated()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Proceed using best-effort hydrated state.
        }

        val waveStore = dependencies.waveStore
        val notificationSink = dependencies.notificationSink

        val beforeTg = runCatchingNonCancellation { dependencies.tgCloudSettingsProvider() }
            ?: TgCloudHostSettings()
        val beforeRestock = runCatchingNonCancellation { dependencies.restockCloudSettingsProvider() }
            ?: CloudRestockHostSettings()

        val tgEnabled = CloudHostHealthScheduler.isTgCloudEnabled(beforeTg)
        val restockEnabled = CloudHostHealthScheduler.isRestockCloudEnabled(beforeRestock)

        if (!tgEnabled && !restockEnabled) {
            clearWaveAndCancelNotification(
                kind = CloudHostDaemonKind.TG_CLOUD,
                waveStore = waveStore,
                notificationSink = notificationSink,
            )
            clearWaveAndCancelNotification(
                kind = CloudHostDaemonKind.RESTOCK_CLOUD,
                waveStore = waveStore,
                notificationSink = notificationSink,
            )
            runCatching { dependencies.cancelPeriodicScheduleIfBothDisabled() }
            return CloudHostHealthRunSummary(selfCancelledBecauseDisabled = true)
        }

        var tgChecked = false
        var tgHealthy: Boolean? = null
        var tgNewlyOffline: NewlyOfflineDaemon? = null

        var restockChecked = false
        var restockHealthy: Boolean? = null
        var restockNewlyOffline: NewlyOfflineDaemon? = null

        var needsLocalFallbackResync = false

        // 1. Probe Telegram 7x24 Cloud Monitor if enabled and not mid-deploy
        if (!tgEnabled) {
            clearWaveAndCancelNotification(
                kind = CloudHostDaemonKind.TG_CLOUD,
                waveStore = waveStore,
                notificationSink = notificationSink,
            )
        } else if (beforeTg.healthState != TgCloudHealthState.DEPLOYING) {
            val wasAlreadyOffline = beforeTg.healthState == TgCloudHealthState.OFFLINE_FALLBACK
            if (!wasAlreadyOffline) {
                // Recovered in foreground since any earlier offline wave -> arm fresh wave detection.
                runCatchingNonCancellation { waveStore?.clear(CloudHostDaemonKind.TG_CLOUD) }
            }
            tgChecked = true
            runCatchingNonCancellation { dependencies.tgCloudHealthChecker() }

            val afterTg = runCatchingNonCancellation { dependencies.tgCloudSettingsProvider() } ?: beforeTg
            val isStillEnabled = CloudHostHealthScheduler.isTgCloudEnabled(afterTg)
            val isNowOffline = isStillEnabled && afterTg.healthState == TgCloudHealthState.OFFLINE_FALLBACK
            val isNowHealthy = isStillEnabled && (
                afterTg.healthState == TgCloudHealthState.HEALTHY ||
                    afterTg.healthState == TgCloudHealthState.PARTIAL_DEGRADED
                )

            when {
                isNowOffline -> {
                    tgHealthy = false
                    needsLocalFallbackResync = true
                    val serverId = afterTg.hostedServerId.orEmpty().trim()
                    val alreadyNotifiedSameHost = runCatchingNonCancellation {
                        waveStore?.getNotifiedServerId(CloudHostDaemonKind.TG_CLOUD)
                    } == serverId
                    if (!wasAlreadyOffline && !alreadyNotifiedSameHost && serverId.isNotEmpty()) {
                        tgNewlyOffline = NewlyOfflineDaemon(
                            kind = CloudHostDaemonKind.TG_CLOUD,
                            serverId = serverId,
                            serverAlias = afterTg.hostedServerAlias.trim().ifBlank { "托管 VPS" },
                            reason = sanitizeNotificationReason(afterTg.lastErrorSummary),
                        )
                        runCatchingNonCancellation {
                            waveStore?.markNotified(CloudHostDaemonKind.TG_CLOUD, serverId)
                        }
                    }
                }

                isNowHealthy -> {
                    tgHealthy = true
                    clearWaveAndCancelNotification(
                        kind = CloudHostDaemonKind.TG_CLOUD,
                        waveStore = waveStore,
                        notificationSink = notificationSink,
                    )
                    if (wasAlreadyOffline) {
                        needsLocalFallbackResync = true
                    }
                }

                !isStillEnabled -> {
                    clearWaveAndCancelNotification(
                        kind = CloudHostDaemonKind.TG_CLOUD,
                        waveStore = waveStore,
                        notificationSink = notificationSink,
                    )
                }
            }
        }

        // 2. Probe VPS Restock Cloud Monitor if enabled and not mid-deploy
        if (!restockEnabled) {
            clearWaveAndCancelNotification(
                kind = CloudHostDaemonKind.RESTOCK_CLOUD,
                waveStore = waveStore,
                notificationSink = notificationSink,
            )
        } else if (beforeRestock.healthState != CloudHostHealthState.DEPLOYING) {
            val wasAlreadyOffline = beforeRestock.healthState == CloudHostHealthState.OFFLINE_FALLBACK
            if (!wasAlreadyOffline) {
                runCatchingNonCancellation { waveStore?.clear(CloudHostDaemonKind.RESTOCK_CLOUD) }
            }
            restockChecked = true
            runCatchingNonCancellation { dependencies.restockCloudHealthChecker() }

            val afterRestock = runCatchingNonCancellation { dependencies.restockCloudSettingsProvider() }
                ?: beforeRestock
            val isStillEnabled = CloudHostHealthScheduler.isRestockCloudEnabled(afterRestock)
            val isNowOffline = isStillEnabled && afterRestock.healthState == CloudHostHealthState.OFFLINE_FALLBACK
            val isNowHealthy = isStillEnabled && (
                afterRestock.healthState == CloudHostHealthState.HEALTHY ||
                    afterRestock.healthState == CloudHostHealthState.SYNC_PENDING
                )

            when {
                isNowOffline -> {
                    restockHealthy = false
                    needsLocalFallbackResync = true
                    val serverId = afterRestock.hostedServerId.orEmpty().trim()
                    val alreadyNotifiedSameHost = runCatchingNonCancellation {
                        waveStore?.getNotifiedServerId(CloudHostDaemonKind.RESTOCK_CLOUD)
                    } == serverId
                    if (!wasAlreadyOffline && !alreadyNotifiedSameHost && serverId.isNotEmpty()) {
                        restockNewlyOffline = NewlyOfflineDaemon(
                            kind = CloudHostDaemonKind.RESTOCK_CLOUD,
                            serverId = serverId,
                            serverAlias = afterRestock.hostedServerAliasSnapshot.trim().ifBlank { "托管 VPS" },
                            reason = sanitizeNotificationReason(afterRestock.lastErrorSummary),
                        )
                        runCatchingNonCancellation {
                            waveStore?.markNotified(CloudHostDaemonKind.RESTOCK_CLOUD, serverId)
                        }
                    }
                }

                isNowHealthy -> {
                    restockHealthy = true
                    clearWaveAndCancelNotification(
                        kind = CloudHostDaemonKind.RESTOCK_CLOUD,
                        waveStore = waveStore,
                        notificationSink = notificationSink,
                    )
                    if (wasAlreadyOffline) {
                        needsLocalFallbackResync = true
                    }
                }

                !isStillEnabled -> {
                    clearWaveAndCancelNotification(
                        kind = CloudHostDaemonKind.RESTOCK_CLOUD,
                        waveStore = waveStore,
                        notificationSink = notificationSink,
                    )
                }
            }
        }

        // 3. Synchronously re-sync local fallback WorkManagers BEFORE worker finishes so cold-start
        //    background wakeups always re-enable local polling before the process is frozen.
        var resynced = false
        if (needsLocalFallbackResync) {
            runCatchingNonCancellation {
                dependencies.syncLocalFallbackSchedulers()
                resynced = true
            }
        }

        // 4. Dispatch coalesced, wave-deduplicated local notifications for newly offline host(s)
        var notificationsCount = 0
        if (notificationSink != null) {
            val tgOff = tgNewlyOffline
            val restockOff = restockNewlyOffline
            if (tgOff != null && restockOff != null && tgOff.serverId == restockOff.serverId) {
                val alias = tgOff.serverAlias.ifBlank { restockOff.serverAlias }
                val reason = tgOff.reason.ifBlank { restockOff.reason }
                notificationSink.postOfflineFallbackNotification(
                    notificationId = PulseNotificationDispatcher.ID_CLOUD_HOST_SHARED_OFFLINE,
                    title = "云端监控主机失联 · $alias",
                    summaryLine = "已自动切换本机兜底巡检（TG 云端与补货托管）",
                    bigText = buildOfflineBigText(
                        alias = alias,
                        daemonDescription = "Telegram 7×24 云端守护与 VPS 补货云端托管",
                        reason = reason,
                    ),
                    openTelegramBotSettings = true,
                )
                notificationsCount += 1
            } else {
                if (tgOff != null) {
                    notificationSink.postOfflineFallbackNotification(
                        notificationId = PulseNotificationDispatcher.ID_CLOUD_HOST_TG_OFFLINE,
                        title = "云端监控主机失联 · ${tgOff.serverAlias}",
                        summaryLine = "已自动切换本机兜底巡检，点击查看托管状态",
                        bigText = buildOfflineBigText(
                            alias = tgOff.serverAlias,
                            daemonDescription = tgOff.kind.displayName,
                            reason = tgOff.reason,
                        ),
                        openTelegramBotSettings = true,
                    )
                    notificationsCount += 1
                }
                if (restockOff != null) {
                    notificationSink.postOfflineFallbackNotification(
                        notificationId = PulseNotificationDispatcher.ID_CLOUD_HOST_RESTOCK_OFFLINE,
                        title = "云端补货主机失联 · ${restockOff.serverAlias}",
                        summaryLine = "已自动切换本机兜底巡检，点击查看补货监控",
                        bigText = buildOfflineBigText(
                            alias = restockOff.serverAlias,
                            daemonDescription = restockOff.kind.displayName,
                            reason = restockOff.reason,
                        ),
                        openTelegramBotSettings = false,
                    )
                    notificationsCount += 1
                }
            }
        }

        return CloudHostHealthRunSummary(
            tgCloudChecked = tgChecked,
            tgCloudHealthy = tgHealthy,
            tgCloudEnteredOfflineFallback = tgNewlyOffline != null,
            restockCloudChecked = restockChecked,
            restockCloudHealthy = restockHealthy,
            restockCloudEnteredOfflineFallback = restockNewlyOffline != null,
            notificationsDispatchedCount = notificationsCount,
            localFallbackResynced = resynced,
        )
    }

    private suspend fun clearWaveAndCancelNotification(
        kind: CloudHostDaemonKind,
        waveStore: CloudHostOfflineWaveStore?,
        notificationSink: CloudHostHealthNotificationSink?,
    ) {
        runCatchingNonCancellation { waveStore?.clear(kind) }
        if (notificationSink != null) {
            val dedicatedId = when (kind) {
                CloudHostDaemonKind.TG_CLOUD -> PulseNotificationDispatcher.ID_CLOUD_HOST_TG_OFFLINE
                CloudHostDaemonKind.RESTOCK_CLOUD -> PulseNotificationDispatcher.ID_CLOUD_HOST_RESTOCK_OFFLINE
            }
            runCatching { notificationSink.cancelOfflineFallbackNotification(dedicatedId) }
            runCatching {
                notificationSink.cancelOfflineFallbackNotification(
                    PulseNotificationDispatcher.ID_CLOUD_HOST_SHARED_OFFLINE,
                )
            }
        }
    }

    private fun buildOfflineBigText(
        alias: String,
        daemonDescription: String,
        reason: String,
    ): String = buildString {
        append("托管主机「")
        append(alias)
        append("」上的")
        append(daemonDescription)
        append("当前失联或守护进程未运行，Anode 已自动切回本机 WorkManager 兜底巡检。")
        if (reason.isNotBlank()) {
            append("\n原因：")
            append(reason)
        }
        append("\n待主机恢复在线并探测通过后，将自动恢复云端托管。")
    }

    private fun sanitizeNotificationReason(rawReason: String?): String {
        val redacted = RemoteHostSshExecutor.redactSecrets(rawReason?.trim().orEmpty())
        return AlertErrorSanitizer.sanitizeErrorSummary(
            rawMessage = redacted,
            maxLength = 120,
        ).orEmpty()
    }

    private suspend inline fun <T> runCatchingNonCancellation(block: suspend () -> T): T? {
        return try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Single shared low-frequency WorkManager [CoroutineWorker] probing active cloud-hosted daemons
 * (`TgCloudCoordinator` and/or `RemoteRestockCoordinator`) in the background, restoring local
 * fallback WorkManagers immediately upon offline detection, and posting wave-deduplicated local
 * notifications through [PulseNotificationDispatcher].
 */
class CloudHostHealthWorker internal constructor(
    appContext: Context,
    workerParams: WorkerParameters,
    private val runnerOverride: (suspend () -> CloudHostHealthRunSummary)?,
) : CoroutineWorker(appContext, workerParams) {

    constructor(
        appContext: Context,
        workerParams: WorkerParameters,
    ) : this(
        appContext = appContext,
        workerParams = workerParams,
        runnerOverride = null,
    )

    override suspend fun doWork(): Result {
        return try {
            val runner = runnerOverride
            if (runner != null) {
                runner()
                return Result.success()
            }

            val deps = resolveDependencies() ?: return Result.success()
            CloudHostHealthRunner(deps).runOnce()
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: UninitializedPropertyAccessException) {
            // SystemJobService can invoke doWork() during ContentProvider init before Application.onCreate()
            // finishes constructing AppContainer; retry cleanly with bounded attempts.
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.success()
        } catch (_: Throwable) {
            // Do NOT loop WorkManager retries on an offline VPS; wait for the next 4h scheduled window.
            Result.success()
        }
    }

    private fun resolveDependencies(): CloudHostHealthDependencies? {
        registeredDependenciesProvider?.invoke()?.let { return it }
        val app = applicationContext
        val container = (app as? AppContainerHost)?.container ?: return null
        return dependenciesFromContainer(
            appContext = app,
            container = container,
        )
    }

    companion object {
        internal const val MAX_RETRY_ATTEMPTS: Int = 2

        @Volatile
        private var registeredDependenciesProvider: (() -> CloudHostHealthDependencies)? = null

        /**
         * Registers the singleton [CloudHostHealthDependencies] provider from `DefaultAppContainer`
         * so cold-start WorkManager runs share the exact in-process coordinators, stores, and
         * local fallback WorkManager schedulers.
         */
        fun registerDependenciesProvider(provider: (() -> CloudHostHealthDependencies)?) {
            registeredDependenciesProvider = provider
        }

        /**
         * Builds production [CloudHostHealthDependencies] from an [AppContainer], ensuring cold-start
         * disk hydration and deterministic local WorkManager fallback re-sync across all 5 schedulers.
         */
        fun dependenciesFromContainer(
            appContext: Context,
            container: AppContainer,
            ensureExtraHydrated: suspend () -> Unit = {},
            radarWorkScheduler: RadarWorkScheduler? = null,
            restockWorkScheduler: RestockWorkScheduler? = null,
            overseasPromoWorkScheduler: OverseasPromoWorkScheduler? = null,
            activityWorkScheduler: ActivityWorkScheduler? = null,
            cloudHostHealthScheduler: CloudHostHealthScheduler? = null,
        ): CloudHostHealthDependencies {
            val safeContext = appContext.applicationContext ?: appContext
            val tgCoordinator = container.tgCloudCoordinator
            val tgCoordinatorImpl = tgCoordinator as? TgCloudCoordinator
            val restockCoordinator = container.remoteRestockHosting.coordinator

            return CloudHostHealthDependencies(
                ensureHydrated = {
                    runCatching { container.alertForwarder.ensureLoaded() }
                    runCatching { container.settingsRepository.awaitLoadedSettings() }
                    runCatching { container.sshVaultRepository.ensureLoaded() }
                    runCatching { tgCoordinatorImpl?.ensureLoadedSettings() }
                    runCatching { container.restockRepository.getSettingsSnapshot() }
                    runCatching { container.fleetRepository.loadPersistedState() }
                    runCatching { ensureExtraHydrated() }
                },
                tgCloudSettingsProvider = {
                    tgCoordinatorImpl?.ensureLoadedSettings() ?: tgCoordinator.stateFlow.value.settings
                },
                tgCloudHealthChecker = {
                    tgCoordinator.checkHealthNow(force = true)
                },
                restockCloudSettingsProvider = {
                    container.restockRepository.getSettingsSnapshot().cloudHost
                },
                restockCloudHealthChecker = {
                    restockCoordinator?.onAppLaunchOrForegroundCheck(
                        force = true,
                        notifyOfflineFallback = false,
                    )
                },
                syncLocalFallbackSchedulers = {
                    // 1. Restock local fallback WorkManager
                    runCatching {
                        val restockSettings = container.restockRepository.getSettingsSnapshot()
                        val hasEnabledWatches = container.restockRepository.getWatchItemsSnapshot()
                            .any { it.isEnabled }
                        (restockWorkScheduler ?: RestockWorkScheduler(safeContext)).sync(
                            settings = restockSettings,
                            hasEnabledWatches = hasEnabledWatches,
                        )
                    }
                    // 2. Radar / Fleet / Overseas / Activity local fallback WorkManagers
                    if (tgCoordinatorImpl != null) {
                        runCatching {
                            val rawRadar = runCatching { container.radarRepository.getPollingSettings() }
                                .getOrDefault(RadarPollingSettings())
                            (radarWorkScheduler ?: RadarWorkScheduler(safeContext)).sync(
                                tgCoordinatorImpl.effectiveRadarPollingSettingsForWorkManager(rawRadar),
                            )
                        }
                        runCatching {
                            container.fleetRepository.loadPersistedState()
                            val fleetSettings = container.fleetRepository.monitorSettingsFlow.value
                            val panels = container.fleetRepository.panelsFlow.value
                            val assets = container.fleetRepository.assetsFlow.value
                            container.fleetWorkScheduler.sync(
                                settings = tgCoordinatorImpl.effectiveFleetMonitorSettingsForWorkManager(
                                    settings = fleetSettings,
                                    panels = panels,
                                    assets = assets,
                                ),
                                hasActiveTargets = FleetWorkScheduler.hasActiveTargets(panels, assets),
                                isPersistedStateLoaded = true,
                            )
                        }
                        runCatching {
                            val overseasSettings = container.overseasPromoMonitorController.settingsFlow.value
                            (overseasPromoWorkScheduler ?: OverseasPromoWorkScheduler(safeContext)).sync(
                                tgCoordinatorImpl.effectiveOverseasPromoSettingsForWorkManager(overseasSettings),
                            )
                        }
                        runCatching {
                            val activitySettings = container.activityMonitorController.settingsFlow.value
                            (activityWorkScheduler ?: ActivityWorkScheduler(safeContext)).sync(
                                tgCoordinatorImpl.effectiveActivitySettingsForWorkManager(activitySettings),
                            )
                        }
                    }
                },
                notificationSink = DispatcherCloudHostNotificationSink(container.notificationDispatcher),
                waveStore = CloudHostOfflineWaveStore.forContext(safeContext),
                cancelPeriodicScheduleIfBothDisabled = {
                    (cloudHostHealthScheduler ?: CloudHostHealthScheduler(safeContext)).sync(
                        shouldSchedule = false,
                        force = true,
                    )
                },
            )
        }
    }
}
