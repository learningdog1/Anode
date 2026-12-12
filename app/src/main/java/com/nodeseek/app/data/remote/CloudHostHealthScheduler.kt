package com.nodeseek.app.data.remote

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorState
import com.nodeseek.app.domain.tgcloud.TgCloudHostSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

internal interface CloudHostHealthWorkManagerGateway {
    fun enqueueUniquePeriodicWork(
        uniqueWorkName: String,
        existingPeriodicWorkPolicy: ExistingPeriodicWorkPolicy,
        request: PeriodicWorkRequest,
    )

    fun cancelUniqueWork(uniqueWorkName: String)
}

internal class AndroidCloudHostHealthWorkManagerGateway(
    appContext: Context,
) : CloudHostHealthWorkManagerGateway {
    private val context = appContext.applicationContext ?: appContext

    private val workManager: WorkManager
        get() = WorkManager.getInstance(context)

    override fun enqueueUniquePeriodicWork(
        uniqueWorkName: String,
        existingPeriodicWorkPolicy: ExistingPeriodicWorkPolicy,
        request: PeriodicWorkRequest,
    ) {
        workManager.enqueueUniquePeriodicWork(
            uniqueWorkName,
            existingPeriodicWorkPolicy,
            request,
        )
    }

    override fun cancelUniqueWork(uniqueWorkName: String) {
        workManager.cancelUniqueWork(uniqueWorkName)
    }
}

/**
 * Single shared, strictly on-demand WorkManager scheduler for [CloudHostHealthWorker].
 *
 * - Registers ONE low-frequency periodic health check (4 hours, [NetworkType.CONNECTED]) ONLY
 *   when at least one cloud-hosted daemon (`TgCloudCoordinator` or `RemoteRestockCoordinator`)
 *   is enabled and bound to a VPS host.
 * - Immediately cancels the unique work when both cloud daemons are disabled or unbound so
 *   non-cloud users incur zero background wakeup overhead.
 */
class CloudHostHealthScheduler internal constructor(
    private val workManagerGateway: CloudHostHealthWorkManagerGateway,
) {
    constructor(appContext: Context) : this(
        AndroidCloudHostHealthWorkManagerGateway(appContext.applicationContext ?: appContext),
    )

    private val observerLock = Any()
    private var observerJob: Job? = null
    private var lastSyncedScheduled: Boolean? = null

    /**
     * Hydrates backing stores via [hydrate] before observing [tgCloudStateFlow] and
     * [restockSettingsFlow], preventing cold-start unloaded defaults from transiently cancelling
     * an already-registered periodic health check.
     */
    fun observeHydrated(
        scope: CoroutineScope,
        hydrate: suspend () -> Unit,
        tgCloudStateFlow: Flow<TgCloudCoordinatorState>,
        restockSettingsFlow: Flow<RestockMonitorSettings>,
    ) {
        synchronized(observerLock) {
            observerJob?.cancel()
            observerJob = scope.launch {
                try {
                    hydrate()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Proceed with latest observable flow values rather than crashing app startup.
                }
                combine(
                    tgCloudStateFlow.map { isTgCloudEnabled(it.settings) },
                    restockSettingsFlow.map { isRestockCloudEnabled(it.cloudHost) },
                ) { tgEnabled, restockEnabled ->
                    tgEnabled || restockEnabled
                }
                    .distinctUntilChanged()
                    .collect { shouldRun ->
                        sync(shouldSchedule = shouldRun)
                    }
            }
        }
    }

    /**
     * Observes [tgCloudStateFlow] and [restockSettingsFlow] gated by [isLoadedFlow].
     */
    fun observe(
        scope: CoroutineScope,
        tgCloudStateFlow: Flow<TgCloudCoordinatorState>,
        restockSettingsFlow: Flow<RestockMonitorSettings>,
        isLoadedFlow: Flow<Boolean> = flowOf(true),
    ) {
        synchronized(observerLock) {
            observerJob?.cancel()
            observerJob = scope.launch {
                combine(
                    isLoadedFlow,
                    tgCloudStateFlow.map { isTgCloudEnabled(it.settings) },
                    restockSettingsFlow.map { isRestockCloudEnabled(it.cloudHost) },
                ) { isLoaded, tgEnabled, restockEnabled ->
                    if (!isLoaded) null else (tgEnabled || restockEnabled)
                }
                    .filterNotNull()
                    .distinctUntilChanged()
                    .collect { shouldRun ->
                        sync(shouldSchedule = shouldRun)
                    }
            }
        }
    }

    fun stopObserving() {
        synchronized(observerLock) {
            observerJob?.cancel()
            observerJob = null
        }
    }

    fun sync(
        tgCloudSettings: TgCloudHostSettings,
        restockCloudSettings: CloudRestockHostSettings,
        force: Boolean = false,
    ) {
        sync(
            shouldSchedule = shouldSchedule(
                tgCloudSettings = tgCloudSettings,
                restockCloudSettings = restockCloudSettings,
            ),
            force = force,
        )
    }

    fun sync(
        shouldSchedule: Boolean,
        force: Boolean = false,
    ) {
        synchronized(observerLock) {
            if (!force && lastSyncedScheduled == shouldSchedule) {
                return
            }
            if (shouldSchedule) {
                val request = buildPeriodicWorkRequest()
                workManagerGateway.enqueueUniquePeriodicWork(
                    uniqueWorkName = UNIQUE_WORK_NAME,
                    existingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.KEEP,
                    request = request,
                )
            } else {
                workManagerGateway.cancelUniqueWork(UNIQUE_WORK_NAME)
            }
            lastSyncedScheduled = shouldSchedule
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME: String = "anode_cloud_host_health_monitor"
        const val WORK_TAG: String = "anode_cloud_host_health_monitor"
        const val HEALTH_CHECK_INTERVAL_HOURS: Long = 4L
        private const val RETRY_BACKOFF_SECONDS: Long = 30L

        fun isTgCloudEnabled(settings: TgCloudHostSettings): Boolean =
            settings.enabled && !settings.hostedServerId.isNullOrBlank()

        fun isRestockCloudEnabled(settings: CloudRestockHostSettings): Boolean =
            settings.enabled && !settings.hostedServerId.isNullOrBlank()

        fun shouldSchedule(
            tgCloudSettings: TgCloudHostSettings,
            restockCloudSettings: CloudRestockHostSettings,
        ): Boolean = isTgCloudEnabled(tgCloudSettings) || isRestockCloudEnabled(restockCloudSettings)

        fun buildConstraints(): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

        fun buildPeriodicWorkRequest(): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<CloudHostHealthWorker>(
                HEALTH_CHECK_INTERVAL_HOURS,
                TimeUnit.HOURS,
            )
                .setInitialDelay(HEALTH_CHECK_INTERVAL_HOURS, TimeUnit.HOURS)
                .setConstraints(buildConstraints())
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    RETRY_BACKOFF_SECONDS,
                    TimeUnit.SECONDS,
                )
                .addTag(WORK_TAG)
                .build()
    }
}
