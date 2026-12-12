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
import com.nodeseek.app.domain.restock.FlareSolverrConfig
import com.nodeseek.app.domain.restock.FlareSolverrPingResult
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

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
    private val flareSolverrClient: FlareSolverrClient? = null,
    private val jitterProvider: () -> Double = { Random.nextDouble(-BLOCK_JITTER_RATIO, BLOCK_JITTER_RATIO) },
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
        flareSolverrClient: FlareSolverrClient? = null,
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
        flareSolverrClient = flareSolverrClient,
    )

    private val _runtimeStatus = MutableStateFlow(RestockRuntimeStatus())
    override val runtimeStatus: StateFlow<RestockRuntimeStatus> = _runtimeStatus.asStateFlow()

    private val _inAppPopupEvents = MutableSharedFlow<InAppMessagePopup>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val inAppPopupEvents: Flow<InAppMessagePopup> = _inAppPopupEvents.asSharedFlow()

    private data class WatchBackoffState(
        val consecutiveBlocks: Int,
        val nextAllowedEpochMillis: Long,
        val targetModifiedAtEpochMillis: Long,
    )

    private val lifecycleLock = Any()
    private val pollMutex = Mutex()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val blockBackoffByWatchId = ConcurrentHashMap<String, WatchBackoffState>()

    private var isStarted: Boolean = false
    private var monitorJob: Job? = null
    private var watchObserverJob: Job? = null
    private var settingsObserverJob: Job? = null

    override fun start() {
        synchronized(lifecycleLock) {
            isStarted = true
            if (watchObserverJob?.isActive != true) {
                watchObserverJob = scope.launch {
                    var previousIds = repository.watchItemsFlow.value.mapTo(HashSet()) { it.id }
                    repository.watchItemsFlow
                        .drop(1)
                        .collect { items ->
                            val currentIds = items.mapTo(HashSet()) { it.id }
                            for (removedId in previousIds) {
                                if (removedId !in currentIds) {
                                    notificationHelper.cancelNotificationForWatch(removedId)
                                    blockBackoffByWatchId.remove(removedId)
                                }
                            }
                            previousIds = currentIds
                            wakeSignal.trySend(Unit)
                        }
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

    override suspend fun testFlareSolverrConnection(config: FlareSolverrConfig): FlareSolverrPingResult {
        val normalized = config.normalized()
        return flareSolverrClient?.pingDetailed(normalized) ?: analyzer.pingFlareSolverr(normalized)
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
                val remoteProbeResult = try {
                    probeViaRemoteResult(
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
                val remoteAnalysis = remoteProbeResult?.getOrNull()
                if (remoteAnalysis != null) {
                    val event = repository.recordCheckResult(
                        watchId = target.id,
                        analysis = remoteAnalysis,
                    )
                    if (event != null) {
                        emitInAppRestockPopup(event)
                        if (settings.urgentNotificationsEnabled) {
                            notificationHelper.postRestockUrgentNotification(event)
                            notificationHelper.cancelSummaryNotification()
                        }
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

                // When cloud hosting is still active & healthy (not in OFFLINE_FALLBACK), do NOT
                // silently fall back to local phone HTTP polling (which would expose local IP).
                val latestCloud = repository.getSettingsSnapshot().cloudHost
                if (latestCloud.shouldPauseLocalPolling) {
                    val failureReason = remoteProbeResult?.exceptionOrNull()?.message?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: "远端 VPS 探测连接失败"
                    val errorAnalysis = StockAnalysisResult(
                        rawUrl = target.rawUrl,
                        resolvedOrderUrl = target.resolvedOrderUrl,
                        finalUrl = target.resolvedOrderUrl,
                        panelType = target.panelType,
                        stockStatus = RestockStockStatus.CHECK_ERROR,
                        matchedSignal = "远端 VPS 探测失败",
                        errorMessage = "云端主机单次检测失败：$failureReason（云端托管运行中，未回退本机网络）",
                        isTransientNetworkError = true,
                        checkedAtEpochMillis = clockMillis(),
                    )
                    _runtimeStatus.update {
                        it.copy(
                            lastCheckEpochMillis = clockMillis(),
                            lastErrorSummary = errorAnalysis.errorMessage,
                        )
                    }
                    return@withLock errorAnalysis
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

            val now = clockMillis()
            val fgActive = isForegroundLoopActive()
            val dueItems = enabledItems.filter { item ->
                if (item.lastCheckedEpochMillis <= 0L) return@filter true
                val backoff = blockBackoffByWatchId[item.id]
                    ?.takeIf { it.targetModifiedAtEpochMillis == item.targetModifiedAtEpochMillis }
                if (backoff != null && now < backoff.nextAllowedEpochMillis) {
                    return@filter false
                }
                if (item.stockStatus == RestockStockStatus.CHECK_ERROR) return@filter true
                val elapsed = now - item.lastCheckedEpochMillis
                if (elapsed < 0L) return@filter true
                val requiredMs = localIntervalMillis(item)
                if (fgActive) {
                    elapsed >= requiredMs
                } else {
                    val graceMs = if (requiredMs > BACKGROUND_DUE_GRACE_MS) BACKGROUND_DUE_GRACE_MS else 0L
                    elapsed >= (requiredMs - graceMs)
                }
            }
            if (dueItems.isEmpty()) {
                return@withLock RestockBackgroundPollOutcome.Completed(
                    checkedCount = 0,
                    restockedCount = 0,
                    errorCount = 0,
                )
            }

            val outcomes = inspectBatchLocked(
                items = dueItems,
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
            val hasCandidateDue = enabledItems.any { item -> isItemDueForForegroundPoll(item, now) }

            if (hasCandidateDue) {
                var didCheck = false
                pollMutex.withLock {
                    val latestSettings = repository.getSettingsSnapshot()
                    if (latestSettings.isMonitorEnabled &&
                        !latestSettings.cloudHost.shouldPauseLocalPolling &&
                        _runtimeStatus.value.isRunningInForeground
                    ) {
                        val lockedNow = clockMillis()
                        val freshDueItems = repository.getWatchItemsSnapshot()
                            .filter { it.isEnabled && isItemDueForForegroundPoll(it, lockedNow) }
                        if (freshDueItems.isNotEmpty()) {
                            inspectBatchLocked(
                                items = freshDueItems,
                                urgentNotificationsEnabled = latestSettings.urgentNotificationsEnabled,
                                emitInAppPopups = true,
                            )
                            didCheck = true
                        }
                    }
                }
                if (didCheck) {
                    continue
                }
                val shouldLoopImmediately = synchronized(lifecycleLock) {
                    !_runtimeStatus.value.isRunningInForeground || !isStarted
                }
                if (shouldLoopImmediately) {
                    continue
                }
                val postLockSettings = repository.getSettingsSnapshot()
                if (!postLockSettings.isMonitorEnabled || postLockSettings.cloudHost.shouldPauseLocalPolling) {
                    continue
                }
            }

            val latestEnabled = repository.getWatchItemsSnapshot().filter { it.isEnabled }
            if (latestEnabled.isEmpty()) {
                wakeSignal.receive()
                continue
            }
            val nextDueAt = latestEnabled.minOf { item -> nextForegroundDueAtMillis(item) }
            val waitMs = (nextDueAt - clockMillis()).coerceAtLeast(MIN_WAIT_SLICE_MS)

            withTimeoutOrNull(waitMs) {
                wakeSignal.receive()
            }
        }
    }

    private fun isItemDueForForegroundPoll(item: RestockWatchItem, nowMillis: Long): Boolean {
        if (item.lastCheckedEpochMillis <= 0L) return true
        if (nowMillis < item.lastCheckedEpochMillis) return true
        return nowMillis >= nextForegroundDueAtMillis(item)
    }

    private fun nextForegroundDueAtMillis(item: RestockWatchItem): Long {
        if (item.lastCheckedEpochMillis <= 0L) return 0L
        val regularDue = item.lastCheckedEpochMillis + localIntervalMillis(item)
        val backoff = blockBackoffByWatchId[item.id]
            ?.takeIf { it.targetModifiedAtEpochMillis == item.targetModifiedAtEpochMillis }
        return if (backoff != null) maxOf(regularDue, backoff.nextAllowedEpochMillis) else regularDue
    }

    private fun updateWatchBlockBackoff(
        item: RestockWatchItem,
        analysis: StockAnalysisResult,
        nowMillis: Long,
    ) {
        val isBlock = analysis.stockStatus == RestockStockStatus.CHECK_ERROR && (
            analysis.httpStatusCode == 429 ||
                analysis.httpStatusCode == 403 ||
                analysis.matchedSignal.contains("Cloudflare", ignoreCase = true) ||
                analysis.matchedSignal.contains("429")
            )
        if (isBlock) {
            val prev = blockBackoffByWatchId[item.id]
                ?.takeIf { it.targetModifiedAtEpochMillis == item.targetModifiedAtEpochMillis }
            val nextBlocks = ((prev?.consecutiveBlocks ?: 0) + 1).coerceAtMost(10)
            val multiplier = (1L shl minOf(nextBlocks, 4)).coerceAtMost(MAX_BLOCK_BACKOFF_MULTIPLIER)
            val baseIntervalMs = localIntervalMillis(item)
            val backedOffMs = minOf(MAX_BLOCK_BACKOFF_MILLIS, baseIntervalMs * multiplier)
            val jitterFactor = 1.0 + jitterProvider().coerceIn(-BLOCK_JITTER_RATIO, BLOCK_JITTER_RATIO)
            val effectiveDelayMs = (backedOffMs * jitterFactor).toLong().coerceAtLeast(baseIntervalMs)
            blockBackoffByWatchId[item.id] = WatchBackoffState(
                consecutiveBlocks = nextBlocks,
                nextAllowedEpochMillis = nowMillis + effectiveDelayMs,
                targetModifiedAtEpochMillis = item.targetModifiedAtEpochMillis,
            )
        } else if (analysis.stockStatus != RestockStockStatus.CHECK_ERROR) {
            blockBackoffByWatchId.remove(item.id)
        }
    }

    private fun emitInAppRestockPopup(event: RestockEventRecord) {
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
    ): StockAnalysisResult? = probeViaRemoteResult(
        settings = settings,
        rawUrl = rawUrl,
        customInStockKeyword = customInStockKeyword,
        customOutOfStockKeyword = customOutOfStockKeyword,
    )?.getOrNull()

    private suspend fun probeViaRemoteResult(
        settings: RestockMonitorSettings,
        rawUrl: String,
        customInStockKeyword: String,
        customOutOfStockKeyword: String,
    ): Result<StockAnalysisResult>? {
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
            )
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Result.failure(t)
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
                            updateWatchBlockBackoff(
                                item = item,
                                analysis = analysis,
                                nowMillis = analysis.checkedAtEpochMillis.takeIf { it > 0L } ?: clockMillis(),
                            )
                            if (event != null) {
                                batchTriggeredEvents.add(event)
                                if (emitInAppPopups) {
                                    emitInAppRestockPopup(event)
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

            if (urgentNotificationsEnabled && batchTriggeredEvents.isNotEmpty()) {
                if (batchTriggeredEvents.size > RestockNotificationHelper.MAX_INDIVIDUAL_RESTOCK_NOTIFICATIONS) {
                    val snapshot = synchronized(batchTriggeredEvents) { batchTriggeredEvents.toList() }
                    notificationHelper.postRestockSummaryNotification(snapshot)
                } else {
                    notificationHelper.cancelSummaryNotification()
                }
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
        private const val BACKGROUND_DUE_GRACE_MS = 15_000L
        private const val MAX_BLOCK_BACKOFF_MULTIPLIER = 16L
        private const val MAX_BLOCK_BACKOFF_MILLIS = 1_800_000L
        private const val BLOCK_JITTER_RATIO = 0.15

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
