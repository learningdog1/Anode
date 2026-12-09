package com.nodeseek.app.data.restock

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.NoOpAlertForwarder
import com.nodeseek.app.domain.radar.InAppMessageKind
import com.nodeseek.app.domain.radar.InAppMessagePopup
import com.nodeseek.app.domain.restock.CloudFlareSolverrMode
import com.nodeseek.app.domain.restock.NoOpRemoteRestockExecutionPort
import com.nodeseek.app.domain.restock.RemoteRestockExecutionPort
import com.nodeseek.app.domain.restock.RestockBackgroundPollOutcome
import com.nodeseek.app.domain.restock.RestockEventRecord
import com.nodeseek.app.domain.restock.RestockMonitorController
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.restock.RestockRepository
import com.nodeseek.app.domain.restock.RestockRuntimeStatus
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.restock.StockAnalysisResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Default [RestockMonitorController] coordinating:
 * - Per-item fast foreground polling (1..60 min intervals) while the app is in the foreground,
 * - Serialized WorkManager background poll passes (via [pollMutex]),
 * - On-demand single/all checks and non-persisted live URL probing,
 * - Deduplicated urgent heads-up restock notifications via [RestockNotificationHelper].
 */
class RestockMonitorControllerImpl(
    private val repository: RestockRepository,
    private val analyzer: StockPageAnalyzer,
    private val notificationHelper: RestockNotificationHelper,
    private val scope: CoroutineScope,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val isUnmeteredNetwork: () -> Boolean = { true },
    private val alertForwarder: AlertForwarder = NoOpAlertForwarder,
    private val remoteExecutionPort: RemoteRestockExecutionPort = NoOpRemoteRestockExecutionPort,
    private val onCloudManualRefresh: (suspend () -> Boolean)? = null,
) : RestockMonitorController {

    constructor(
        appContext: Context,
        repository: RestockRepository,
        analyzer: StockPageAnalyzer,
        notificationHelper: RestockNotificationHelper,
        scope: CoroutineScope,
        clockMillis: () -> Long = System::currentTimeMillis,
        alertForwarder: AlertForwarder = NoOpAlertForwarder,
        remoteExecutionPort: RemoteRestockExecutionPort = NoOpRemoteRestockExecutionPort,
        onCloudManualRefresh: (suspend () -> Boolean)? = null,
    ) : this(
        repository = repository,
        analyzer = analyzer,
        notificationHelper = notificationHelper,
        scope = scope,
        clockMillis = clockMillis,
        isUnmeteredNetwork = { defaultIsUnmeteredNetwork(appContext) },
        alertForwarder = alertForwarder,
        remoteExecutionPort = remoteExecutionPort,
        onCloudManualRefresh = onCloudManualRefresh,
    )

    private val _runtimeStatus = MutableStateFlow(RestockRuntimeStatus())
    override val runtimeStatus: StateFlow<RestockRuntimeStatus> = _runtimeStatus.asStateFlow()

    private val _inAppPopupEvents = MutableSharedFlow<InAppMessagePopup>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val inAppPopupEvents: Flow<InAppMessagePopup> = _inAppPopupEvents.asSharedFlow()

    private val lifecycleLock = Any()
    private val pollMutex = Mutex()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    private var isStarted: Boolean = false
    private var monitorJob: Job? = null
    private var watchObserverJob: Job? = null
    private var settingsObserverJob: Job? = null

    override fun start() {
        synchronized(lifecycleLock) {
            isStarted = true
            if (watchObserverJob?.isActive != true) {
                watchObserverJob = scope.launch {
                    repository.watchItemsFlow
                        .drop(1)
                        .collect { wakeSignal.trySend(Unit) }
                }
            }
            if (settingsObserverJob?.isActive != true) {
                settingsObserverJob = scope.launch {
                    repository.settingsFlow
                        .drop(1)
                        .collect { wakeSignal.trySend(Unit) }
                }
            }
            if (_runtimeStatus.value.isRunningInForeground) {
                launchForegroundLoopLocked()
            }
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            isStarted = false
            watchObserverJob?.cancel()
            watchObserverJob = null
            settingsObserverJob?.cancel()
            settingsObserverJob = null
            monitorJob?.cancel()
            monitorJob = null
            _runtimeStatus.update {
                it.copy(isCheckingNow = false, checkingItemIds = emptySet())
            }
        }
    }

    override fun onForegroundChanged(inForeground: Boolean) {
        synchronized(lifecycleLock) {
            val previous = _runtimeStatus.value.isRunningInForeground
            _runtimeStatus.update { it.copy(isRunningInForeground = inForeground) }
            if (inForeground) {
                if (isStarted && monitorJob?.isActive != true) {
                    launchForegroundLoopLocked()
                } else if (previous != inForeground) {
                    wakeSignal.trySend(Unit)
                }
            } else if (previous != inForeground) {
                // Wake foreground loop so it exits promptly and hands off background checks to WorkManager.
                wakeSignal.trySend(Unit)
            }
        }
    }

    override fun triggerImmediateCheckAll() {
        scope.launch {
            checkAllNow(onlyEnabled = true)
        }
    }

    override fun triggerCheckSingle(watchId: String) {
        scope.launch {
            checkWatchNow(watchId)
        }
    }

    override suspend fun probeUrl(
        rawUrl: String,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
    ): StockAnalysisResult {
        val settings = repository.getSettingsSnapshot()
        probeViaRemoteIfActive(
            settings = settings,
            rawUrl = rawUrl,
            customInStockKeyword = customInStockKeyword,
            customOutOfStockKeyword = customOutOfStockKeyword,
        )?.let { remoteResult ->
            return remoteResult
        }
        return analyzer.analyzeUrl(
            rawUrl = rawUrl,
            customInStockKeyword = customInStockKeyword,
            customOutOfStockKeyword = customOutOfStockKeyword,
        )
    }

    override suspend fun checkWatchNow(watchId: String): StockAnalysisResult? =
        pollMutex.withLock {
            val target = repository.getWatchItemsSnapshot().firstOrNull { it.id == watchId }
                ?: return@withLock null
            val settings = repository.getSettingsSnapshot()
            if (canUseRemoteProbe(settings)) {
                _runtimeStatus.update {
                    it.copy(
                        isCheckingNow = true,
                        checkingItemIds = it.checkingItemIds + target.id,
                        lastErrorSummary = null,
                    )
                }
                val remoteAnalysis = try {
                    probeViaRemoteIfActive(
                        settings = settings,
                        rawUrl = target.rawUrl,
                        customInStockKeyword = target.customInStockKeyword,
                        customOutOfStockKeyword = target.customOutOfStockKeyword,
                    )
                } finally {
                    _runtimeStatus.update {
                        it.copy(
                            isCheckingNow = false,
                            checkingItemIds = it.checkingItemIds - target.id,
                        )
                    }
                }
                if (remoteAnalysis != null) {
                    val event = repository.recordCheckResult(
                        watchId = target.id,
                        analysis = remoteAnalysis,
                    )
                    if (event != null && settings.urgentNotificationsEnabled) {
                        notificationHelper.postRestockUrgentNotification(event)
                    }
                    _runtimeStatus.update {
                        it.copy(
                            lastCheckEpochMillis = clockMillis(),
                            lastErrorSummary = if (remoteAnalysis.stockStatus == RestockStockStatus.CHECK_ERROR) {
                                remoteAnalysis.errorMessage
                            } else {
                                null
                            },
                        )
                    }
                    return@withLock remoteAnalysis
                }
            }

            val results = inspectBatchLocked(
                items = listOf(target),
                urgentNotificationsEnabled = settings.urgentNotificationsEnabled,
            )
            results.firstOrNull()?.analysis
        }

    override suspend fun checkAllNow(onlyEnabled: Boolean): List<StockAnalysisResult> =
        pollMutex.withLock {
            val allItems = repository.getWatchItemsSnapshot()
            val targets = if (onlyEnabled) allItems.filter { it.isEnabled } else allItems
            if (targets.isEmpty()) {
                _runtimeStatus.update {
                    it.copy(lastCheckEpochMillis = clockMillis(), lastErrorSummary = null)
                }
                return@withLock emptyList()
            }
            val settings = repository.getSettingsSnapshot()
            if (settings.cloudHost.shouldPauseLocalPolling && onCloudManualRefresh != null) {
                _runtimeStatus.update {
                    it.copy(
                        isCheckingNow = true,
                        lastErrorSummary = null,
                    )
                }
                val refreshed = try {
                    onCloudManualRefresh.invoke()
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    false
                } finally {
                    _runtimeStatus.update { it.copy(isCheckingNow = false) }
                }

                val latestSettings = repository.getSettingsSnapshot()
                if (refreshed || latestSettings.cloudHost.shouldPauseLocalPolling) {
                    val refreshedItems = repository.getWatchItemsSnapshot()
                    val refreshedTargets = if (onlyEnabled) refreshedItems.filter { it.isEnabled } else refreshedItems
                    _runtimeStatus.update {
                        it.copy(
                            lastCheckEpochMillis = clockMillis(),
                            lastErrorSummary = latestSettings.cloudHost.lastErrorSummary,
                        )
                    }
                    return@withLock refreshedTargets.map { item ->
                        StockAnalysisResult(
                            rawUrl = item.rawUrl,
                            resolvedOrderUrl = item.resolvedOrderUrl,
                            finalUrl = item.resolvedOrderUrl,
                            panelType = item.panelType,
                            stockStatus = item.stockStatus,
                            detectedTitle = item.title,
                            detectedPriceHint = item.priceHint,
                            matchedSignal = item.lastEvidenceSummary,
                            errorMessage = item.lastErrorMessage,
                            checkedAtEpochMillis = item.lastCheckedEpochMillis.takeIf { it > 0L } ?: clockMillis(),
                        )
                    }
                }
            }
            val outcomes = inspectBatchLocked(
                items = targets,
                urgentNotificationsEnabled = settings.urgentNotificationsEnabled,
            )
            outcomes.map { it.analysis }
        }

    override suspend fun runBackgroundPollPass(): RestockBackgroundPollOutcome =
        pollMutex.withLock {
            val settings = repository.getSettingsSnapshot()
            if (!settings.isMonitorEnabled) {
                return@withLock RestockBackgroundPollOutcome.Skipped(
                    RestockBackgroundPollOutcome.Skipped.SkipReason.DISABLED,
                )
            }
            if (settings.cloudHost.shouldPauseLocalPolling) {
                return@withLock RestockBackgroundPollOutcome.Skipped(
                    RestockBackgroundPollOutcome.Skipped.SkipReason.CLOUD_HOSTED_ACTIVE,
                )
            }
            if (settings.wifiOnlyInBackground && !isUnmeteredNetwork()) {
                return@withLock RestockBackgroundPollOutcome.Skipped(
                    RestockBackgroundPollOutcome.Skipped.SkipReason.UNMETERED_NETWORK_REQUIRED,
                )
            }
            val enabledItems = repository.getWatchItemsSnapshot().filter { it.isEnabled }
            if (enabledItems.isEmpty()) {
                return@withLock RestockBackgroundPollOutcome.Skipped(
                    RestockBackgroundPollOutcome.Skipped.SkipReason.NO_ENABLED_WATCHES,
                )
            }

            val outcomes = inspectBatchLocked(
                items = enabledItems,
                urgentNotificationsEnabled = settings.urgentNotificationsEnabled,
            )

            val restockedCount = outcomes.count { it.triggeredRestockWave }
            val errorOutcomes = outcomes.filter { it.analysis.stockStatus == RestockStockStatus.CHECK_ERROR }
            val allTransientFailures = outcomes.isNotEmpty() &&
                errorOutcomes.size == outcomes.size &&
                errorOutcomes.all { it.analysis.isTransientNetworkError }

            if (allTransientFailures) {
                RestockBackgroundPollOutcome.Retry(
                    reason = errorOutcomes.first().analysis.errorMessage ?: "Transient network failure",
                )
            } else {
                RestockBackgroundPollOutcome.Completed(
                    checkedCount = outcomes.size,
                    restockedCount = restockedCount,
                    errorCount = errorOutcomes.size,
                    errorSummary = errorOutcomes.firstOrNull()?.analysis?.errorMessage,
                )
            }
        }

    internal fun isForegroundLoopActive(): Boolean =
        synchronized(lifecycleLock) { monitorJob?.isActive == true }

    private fun launchForegroundLoopLocked() {
        if (monitorJob?.isActive == true) return
        wakeSignal.tryReceive()
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            runForegroundPollingLoop()
        }
        monitorJob = launched
        launched.start()
    }

    private suspend fun runForegroundPollingLoop() {
        val selfJob = currentCoroutineContext()[Job]
        while (currentCoroutineContext().isActive) {
            val shouldExit = synchronized(lifecycleLock) {
                if (!_runtimeStatus.value.isRunningInForeground || !isStarted) {
                    if (monitorJob === selfJob) {
                        monitorJob = null
                    }
                    true
                } else {
                    false
                }
            }
            if (shouldExit) break

            val settings = repository.getSettingsSnapshot()
            val enabledItems = repository.getWatchItemsSnapshot().filter { it.isEnabled }

            if (!settings.isMonitorEnabled ||
                enabledItems.isEmpty() ||
                settings.cloudHost.shouldPauseLocalPolling
            ) {
                wakeSignal.receive()
                continue
            }

            val now = clockMillis()
            val dueItems = enabledItems.filter { item ->
                val intervalMs = localIntervalMillis(item)
                item.lastCheckedEpochMillis <= 0L || (now - item.lastCheckedEpochMillis) >= intervalMs
            }

            if (dueItems.isNotEmpty()) {
                pollMutex.withLock {
                    val latestSettings = repository.getSettingsSnapshot()
                    if (latestSettings.isMonitorEnabled &&
                        !latestSettings.cloudHost.shouldPauseLocalPolling &&
                        _runtimeStatus.value.isRunningInForeground
                    ) {
                        inspectBatchLocked(
                            items = dueItems,
                            urgentNotificationsEnabled = latestSettings.urgentNotificationsEnabled,
                            emitInAppPopups = true,
                        )
                    }
                }
                continue
            }

            val nextDueAt = enabledItems.minOf { item ->
                item.lastCheckedEpochMillis + localIntervalMillis(item)
            }
            val waitMs = (nextDueAt - clockMillis()).coerceAtLeast(MIN_WAIT_SLICE_MS)

            withTimeoutOrNull(waitMs) {
                wakeSignal.receive()
            }
        }
    }

    private fun canUseRemoteProbe(settings: RestockMonitorSettings): Boolean {
        val cloud = settings.cloudHost
        return cloud.shouldPauseLocalPolling &&
            !cloud.hostedServerId.isNullOrBlank() &&
            remoteExecutionPort.isAvailable
    }

    private suspend fun probeViaRemoteIfActive(
        settings: RestockMonitorSettings,
        rawUrl: String,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
    ): StockAnalysisResult? {
        if (!canUseRemoteProbe(settings)) return null
        val cloud = settings.cloudHost
        val serverId = cloud.hostedServerId ?: return null
        val flareUrl = cloud.effectiveFlareSolverrUrl
        val flareEnabled = cloud.flareSolverrMode != CloudFlareSolverrMode.DISABLED && flareUrl.isNotBlank()
        return try {
            remoteExecutionPort.probeUrlViaRemote(
                serverId = serverId,
                rawUrl = rawUrl,
                customInStockKeyword = customInStockKeyword,
                customOutOfStockKeyword = customOutOfStockKeyword,
                flareSolverrEnabled = flareEnabled,
                flareSolverrUrl = flareUrl,
                flareSolverrTimeoutMillis = cloud.flareSolverrTimeoutMillis,
            ).getOrNull()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
    }

    private fun localIntervalMillis(item: RestockWatchItem): Long {
        val localSeconds = maxOf(
            item.effectivePollIntervalSeconds,
            RestockWatchItem.MIN_LOCAL_POLL_INTERVAL_SECONDS,
        )
        return localSeconds * 1_000L
    }

    private data class ItemCheckOutcome(
        val watchId: String,
        val analysis: StockAnalysisResult,
        val triggeredRestockWave: Boolean,
    )

    private suspend fun inspectBatchLocked(
        items: List<RestockWatchItem>,
        urgentNotificationsEnabled: Boolean,
        emitInAppPopups: Boolean = false,
    ): List<ItemCheckOutcome> {
        val ids = items.map { it.id }.toSet()
        _runtimeStatus.update {
            it.copy(
                isCheckingNow = true,
                checkingItemIds = it.checkingItemIds + ids,
                lastErrorSummary = null,
            )
        }

        val semaphore = Semaphore(MAX_CONCURRENT_CHECKS)
        val individualNotifiedCount = AtomicInteger(0)
        val batchTriggeredEvents = Collections.synchronizedList(ArrayList<RestockEventRecord>())
        return try {
            val outcomes = coroutineScope {
                items.map { item ->
                    async {
                        semaphore.withPermit {
                            val analysis = try {
                                analyzer.analyzeUrl(
                                    rawUrl = item.rawUrl,
                                    customInStockKeyword = item.customInStockKeyword,
                                    customOutOfStockKeyword = item.customOutOfStockKeyword,
                                )
                            } catch (c: CancellationException) {
                                throw c
                            } catch (t: Throwable) {
                                StockAnalysisResult(
                                    rawUrl = item.rawUrl,
                                    resolvedOrderUrl = item.resolvedOrderUrl,
                                    finalUrl = item.resolvedOrderUrl,
                                    panelType = item.panelType,
                                    stockStatus = RestockStockStatus.CHECK_ERROR,
                                    matchedSignal = "检测异常",
                                    errorMessage = t.message ?: "检测失败",
                                    isTransientNetworkError = true,
                                    checkedAtEpochMillis = clockMillis(),
                                )
                            }

                            val event = repository.recordCheckResult(
                                watchId = item.id,
                                analysis = analysis,
                            )
                            if (event != null) {
                                batchTriggeredEvents.add(event)
                                if (emitInAppPopups) {
                                    val pricePrefix = event.priceHint.trim().takeIf { it.isNotEmpty() }
                                        ?.let { "$it · " }
                                        .orEmpty()
                                    val summary = "$pricePrefix${event.evidenceSummary.ifBlank { "检测到商品有货，点击查看补货动态" }}"
                                    _inAppPopupEvents.tryEmit(
                                        InAppMessagePopup(
                                            dedupKey = "restock:${event.id}",
                                            kind = InAppMessageKind.RESTOCK_AVAILABLE,
                                            itemId = event.detectedAtEpochMillis,
                                            senderUid = 0L,
                                            senderName = event.panelType.displayName.ifBlank { "补货监控" },
                                            title = event.watchTitle.ifBlank { "VPS 监控已补货" },
                                            previewText = summary,
                                            emittedAtEpochMillis = event.detectedAtEpochMillis,
                                            restockEventId = event.id,
                                        ),
                                    )
                                }
                                if (urgentNotificationsEnabled &&
                                    individualNotifiedCount.incrementAndGet() <=
                                    RestockNotificationHelper.MAX_INDIVIDUAL_RESTOCK_NOTIFICATIONS
                                ) {
                                    notificationHelper.postRestockUrgentNotification(event)
                                }
                                try {
                                    alertForwarder.forward(
                                        ForwardableAlertEvent.RestockAvailable(
                                            watchId = event.watchItemId,
                                            watchTitle = event.watchTitle,
                                            resolvedOrderUrl = event.resolvedOrderUrl,
                                            priceHint = event.priceHint,
                                            panelTypeLabel = event.panelType.displayName,
                                            evidenceSummary = event.evidenceSummary,
                                            occurredAtEpochMillis = event.detectedAtEpochMillis,
                                        ),
                                    )
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (_: Throwable) {
                                    // External alert forwarding errors never fail restock checks.
                                }
                            }
                            _runtimeStatus.update { state ->
                                state.copy(checkingItemIds = state.checkingItemIds - item.id)
                            }
                            ItemCheckOutcome(
                                watchId = item.id,
                                analysis = analysis,
                                triggeredRestockWave = event != null,
                            )
                        }
                    }
                }.awaitAll()
            }

            if (urgentNotificationsEnabled &&
                batchTriggeredEvents.size > RestockNotificationHelper.MAX_INDIVIDUAL_RESTOCK_NOTIFICATIONS
            ) {
                val snapshot = synchronized(batchTriggeredEvents) { batchTriggeredEvents.toList() }
                notificationHelper.postRestockSummaryNotification(snapshot)
            }

            val firstError = outcomes.firstOrNull {
                it.analysis.stockStatus == RestockStockStatus.CHECK_ERROR
            }?.analysis?.errorMessage

            _runtimeStatus.update {
                it.copy(
                    isCheckingNow = false,
                    checkingItemIds = it.checkingItemIds - ids,
                    lastCheckEpochMillis = clockMillis(),
                    lastErrorSummary = firstError,
                )
            }
            outcomes
        } finally {
            _runtimeStatus.update {
                it.copy(
                    isCheckingNow = false,
                    checkingItemIds = it.checkingItemIds - ids,
                )
            }
        }
    }

    companion object {
        private const val MAX_CONCURRENT_CHECKS = 3
        private const val MIN_WAIT_SLICE_MS = 2_000L

        internal fun defaultIsUnmeteredNetwork(context: Context): Boolean {
            return runCatching {
                val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }.getOrDefault(true)
        }
    }
}
