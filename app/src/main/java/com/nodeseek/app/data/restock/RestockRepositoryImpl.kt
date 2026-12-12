package com.nodeseek.app.data.restock

import android.content.Context
import com.nodeseek.app.domain.backup.RestockBackupDto
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RemoteSnapshotMergeResult
import com.nodeseek.app.domain.restock.RemoteWatchStatusSnapshot
import com.nodeseek.app.domain.restock.RestockEventRecord
import com.nodeseek.app.domain.restock.RestockMonitorSettings
import com.nodeseek.app.domain.restock.RestockRepository
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.restock.StockAnalysisResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import kotlin.math.abs

internal object RestockLoadStateRegistry {
    private val loadedFlows = Collections.synchronizedMap(WeakHashMap<StateFlow<*>, StateFlow<Boolean>>())

    fun register(watchItemsFlow: StateFlow<*>, loadedFlow: StateFlow<Boolean>) {
        loadedFlows[watchItemsFlow] = loadedFlow
    }

    fun loadedFlowFor(watchItemsFlow: Any): StateFlow<Boolean>? =
        loadedFlows[watchItemsFlow]
}

@Serializable
internal data class RestockStoreSnapshot(
    val version: Int = 1,
    val watchItems: List<RestockWatchItem> = emptyList(),
    val events: List<RestockEventRecord> = emptyList(),
    val settings: RestockMonitorSettings = RestockMonitorSettings(),
)

/**
 * Thread-safe persistent JSON store (`context.filesDir/restock_monitor_store.json`)
 * for VPS restock watch items, restock transition history, and monitor settings.
 *
 * Uses atomic temp-file writes guarded by a [Mutex] so foreground UI edits, fast polling,
 * and WorkManager background checks never corrupt storage or require Room migrations.
 * Disk hydration runs asynchronously on [Dispatchers.IO] (and is awaited before any suspend
 * read/write) so cold-start construction never blocks the main thread.
 */
class RestockRepositoryImpl(
    private val storeFile: File,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val remotePushOverrideStore: RemotePushOverrideStore? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : RestockRepository {

    constructor(
        context: Context,
        clockMillis: () -> Long = System::currentTimeMillis,
        remotePushOverrideStore: RemotePushOverrideStore? = null,
    ) : this(
        storeFile = File((context.applicationContext ?: context).filesDir, STORE_FILE_NAME),
        clockMillis = clockMillis,
        remotePushOverrideStore = remotePushOverrideStore,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val mutex = Mutex()
    private val preloadScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Volatile
    private var diskLoaded = false
    private val _isLoadedFlow = MutableStateFlow(false)

    private val _watchItemsFlow = MutableStateFlow<List<RestockWatchItem>>(emptyList())
    override val watchItemsFlow: StateFlow<List<RestockWatchItem>> = _watchItemsFlow.asStateFlow().also {
        RestockLoadStateRegistry.register(it, _isLoadedFlow.asStateFlow())
    }

    private val _eventHistoryFlow = MutableStateFlow<List<RestockEventRecord>>(emptyList())
    override val eventHistoryFlow: StateFlow<List<RestockEventRecord>> = _eventHistoryFlow.asStateFlow()

    private val _settingsFlow = MutableStateFlow(RestockMonitorSettings().normalized())
    override val settingsFlow: StateFlow<RestockMonitorSettings> = _settingsFlow.asStateFlow()

    init {
        preloadScope.launch {
            mutex.withLock {
                ensureDiskLoadedLocked()
            }
        }
    }

    internal fun close() {
        preloadScope.cancel()
    }

    private suspend fun ensureDiskLoadedLocked() {
        if (diskLoaded) return
        val snapshot = withContext(ioDispatcher) {
            readSnapshotFromDiskSync()
        }
        _watchItemsFlow.value = snapshot.watchItems
        _eventHistoryFlow.value = snapshot.events
        _settingsFlow.value = snapshot.settings.normalized()
        diskLoaded = true
        _isLoadedFlow.value = true
    }

    override suspend fun getWatchItemsSnapshot(): List<RestockWatchItem> =
        mutex.withLock {
            ensureDiskLoadedLocked()
            _watchItemsFlow.value
        }

    override suspend fun getEventHistorySnapshot(): List<RestockEventRecord> =
        mutex.withLock {
            ensureDiskLoadedLocked()
            _eventHistoryFlow.value
        }

    override suspend fun getSettingsSnapshot(): RestockMonitorSettings =
        mutex.withLock {
            ensureDiskLoadedLocked()
            _settingsFlow.value
        }

    override suspend fun addOrUpdateWatch(item: RestockWatchItem): RestockWatchItem =
        mutex.withLock {
            ensureDiskLoadedLocked()
            val normalizedUrl = MerchantLinkDetector.resolveOrderUrl(item.rawUrl)
                .ifBlank { item.resolvedOrderUrl.trim() }
            val resolvedPanel = if (item.panelType == MerchantPanelType.GENERIC) {
                MerchantLinkDetector.inferPanelTypeFromUrl(normalizedUrl)
            } else {
                item.panelType
            }
            val currentList = _watchItemsFlow.value
            val existing = currentList.firstOrNull { it.id == item.id }
            val urlChanged = existing != null &&
                !urlsEquivalent(normalizedUrl, existing.resolvedOrderUrl)
            val keywordsChanged = existing != null && (
                item.customInStockKeyword.trim() != existing.customInStockKeyword ||
                    item.customOutOfStockKeyword.trim() != existing.customOutOfStockKeyword
                )
            val targetChanged = urlChanged || keywordsChanged
            val needsTargetReset = targetChanged &&
                item.lastCheckedEpochMillis == existing.lastCheckedEpochMillis
            val effectiveStatus = if (needsTargetReset) RestockStockStatus.UNKNOWN else item.stockStatus
            val effectiveLastChecked = if (needsTargetReset) 0L else item.lastCheckedEpochMillis

            val rawIntervalSeconds = when {
                item.pollIntervalSeconds <= 0 ->
                    item.pollIntervalMinutes.coerceAtLeast(RestockWatchItem.MIN_POLL_INTERVAL_MINUTES) * 60
                existing != null &&
                    item.pollIntervalSeconds == existing.pollIntervalSeconds &&
                    item.pollIntervalMinutes != existing.pollIntervalMinutes ->
                    item.pollIntervalMinutes.coerceAtLeast(RestockWatchItem.MIN_POLL_INTERVAL_MINUTES) * 60
                else -> item.pollIntervalSeconds
            }
            val allowSubMinute = _settingsFlow.value.cloudHost.enabled
            val clampedSeconds = RestockWatchItem.clampPollIntervalSeconds(
                seconds = rawIntervalSeconds,
                allowSubMinute = allowSubMinute,
            )
            val syncedMinutes = RestockWatchItem.minutesFromSeconds(clampedSeconds)
            val nextTargetModifiedAt = when {
                targetChanged -> clockMillis()
                existing != null -> existing.targetModifiedAtEpochMillis
                else -> item.targetModifiedAtEpochMillis.coerceAtLeast(0L)
            }

            val normalizedItem = item.copy(
                id = item.id.ifBlank { UUID.randomUUID().toString() },
                title = item.title.trim().ifBlank { existing?.title ?: DEFAULT_WATCH_TITLE },
                rawUrl = item.rawUrl.trim(),
                resolvedOrderUrl = normalizedUrl,
                panelType = resolvedPanel,
                priceHint = item.priceHint.trim(),
                customInStockKeyword = item.customInStockKeyword.trim(),
                customOutOfStockKeyword = item.customOutOfStockKeyword.trim(),
                pollIntervalMinutes = syncedMinutes,
                pollIntervalSeconds = clampedSeconds,
                stockStatus = effectiveStatus,
                lastCheckedEpochMillis = effectiveLastChecked,
                consecutiveErrors = if (needsTargetReset) 0 else item.consecutiveErrors,
                lastErrorMessage = if (needsTargetReset) null else item.lastErrorMessage,
                lastEvidenceSummary = if (needsTargetReset) "" else item.lastEvidenceSummary,
                alertWaveArmed = when {
                    needsTargetReset -> false
                    effectiveStatus == RestockStockStatus.OUT_OF_STOCK -> true
                    effectiveStatus == RestockStockStatus.IN_STOCK -> false
                    effectiveStatus == RestockStockStatus.UNKNOWN && effectiveLastChecked <= 0L -> false
                    targetChanged -> item.alertWaveArmed
                    else -> existing?.alertWaveArmed ?: item.alertWaveArmed
                },
                targetModifiedAtEpochMillis = nextTargetModifiedAt,
            )

            val updatedList = if (existing != null) {
                currentList.map { if (it.id == normalizedItem.id) normalizedItem else it }
            } else {
                listOf(normalizedItem) + currentList
            }

            persistLocked(
                RestockStoreSnapshot(
                    watchItems = updatedList,
                    events = _eventHistoryFlow.value,
                    settings = _settingsFlow.value,
                ),
            )
            normalizedItem
        }

    override suspend fun removeWatch(id: String) {
        mutex.withLock {
            ensureDiskLoadedLocked()
            val updated = _watchItemsFlow.value.filterNot { it.id == id }
            if (updated.size == _watchItemsFlow.value.size) return
            persistLocked(
                RestockStoreSnapshot(
                    watchItems = updated,
                    events = _eventHistoryFlow.value,
                    settings = _settingsFlow.value,
                ),
            )
        }
    }

    override suspend fun setWatchEnabled(id: String, enabled: Boolean) {
        mutex.withLock {
            ensureDiskLoadedLocked()
            val current = _watchItemsFlow.value
            val target = current.firstOrNull { it.id == id } ?: return
            if (target.isEnabled == enabled) return
            val updated = current.map { item ->
                if (item.id == id) item.copy(isEnabled = enabled) else item
            }
            persistLocked(
                RestockStoreSnapshot(
                    watchItems = updated,
                    events = _eventHistoryFlow.value,
                    settings = _settingsFlow.value,
                ),
            )
        }
    }

    override suspend fun updateWatchPollInterval(id: String, intervalMinutes: Int) {
        val clampedMinutes = RestockWatchItem.clampPollInterval(intervalMinutes)
        updateWatchPollIntervalSeconds(id = id, intervalSeconds = clampedMinutes * 60)
    }

    override suspend fun updateWatchPollIntervalSeconds(id: String, intervalSeconds: Int) {
        mutex.withLock {
            ensureDiskLoadedLocked()
            val allowSubMinute = _settingsFlow.value.cloudHost.enabled
            val clampedSeconds = RestockWatchItem.clampPollIntervalSeconds(
                seconds = intervalSeconds,
                allowSubMinute = allowSubMinute,
            )
            val syncedMinutes = RestockWatchItem.minutesFromSeconds(clampedSeconds)
            val current = _watchItemsFlow.value
            val target = current.firstOrNull { it.id == id } ?: return
            if (target.pollIntervalSeconds == clampedSeconds &&
                target.pollIntervalMinutes == syncedMinutes
            ) {
                return
            }
            val updated = current.map { item ->
                if (item.id == id) {
                    item.copy(
                        pollIntervalSeconds = clampedSeconds,
                        pollIntervalMinutes = syncedMinutes,
                    )
                } else {
                    item
                }
            }
            persistLocked(
                RestockStoreSnapshot(
                    watchItems = updated,
                    events = _eventHistoryFlow.value,
                    settings = _settingsFlow.value,
                ),
            )
        }
    }

    override suspend fun recordCheckResult(
        watchId: String,
        analysis: StockAnalysisResult,
    ): RestockEventRecord? = mutex.withLock {
        ensureDiskLoadedLocked()
        val currentItems = _watchItemsFlow.value
        val existing = currentItems.firstOrNull { it.id == watchId } ?: return@withLock null

        val checkedAt = if (analysis.checkedAtEpochMillis > 0L) {
            analysis.checkedAtEpochMillis
        } else {
            clockMillis()
        }

        val previousStatus = existing.stockStatus
        val newStatus = analysis.stockStatus
        val wasArmed = existing.alertWaveArmed || previousStatus == RestockStockStatus.OUT_OF_STOCK

        // Only trigger a restock wave when transitioning into IN_STOCK while armed (having been OUT_OF_STOCK).
        // Repeated IN_STOCK polls or IN_STOCK -> CHECK_ERROR -> IN_STOCK remain disarmed and deduped.
        val isNewRestockWave = (newStatus == RestockStockStatus.IN_STOCK) && wasArmed

        val nextArmed = when (newStatus) {
            RestockStockStatus.OUT_OF_STOCK -> true
            RestockStockStatus.IN_STOCK -> false
            RestockStockStatus.CHECK_ERROR,
            RestockStockStatus.UNKNOWN,
            -> wasArmed
        }

        val nextPanel = if (analysis.panelType != MerchantPanelType.GENERIC) {
            analysis.panelType
        } else {
            existing.panelType
        }

        val nextTitle = resolveUpgradedTitle(
            currentTitle = existing.title,
            detectedTitle = analysis.detectedTitle,
            resolvedOrderUrl = existing.resolvedOrderUrl,
        )
        val nextPriceHint = existing.priceHint.ifBlank { analysis.detectedPriceHint.trim() }
        val nextErrors = if (newStatus == RestockStockStatus.CHECK_ERROR) {
            existing.consecutiveErrors + 1
        } else {
            0
        }

        val updatedItem = existing.copy(
            title = nextTitle,
            panelType = nextPanel,
            priceHint = nextPriceHint,
            stockStatus = newStatus,
            lastCheckedEpochMillis = checkedAt,
            lastRestockedEpochMillis = if (isNewRestockWave) checkedAt else existing.lastRestockedEpochMillis,
            consecutiveErrors = nextErrors,
            lastErrorMessage = if (newStatus == RestockStockStatus.CHECK_ERROR) {
                analysis.errorMessage ?: analysis.matchedSignal
            } else {
                null
            },
            lastEvidenceSummary = analysis.matchedSignal,
            alertWaveArmed = nextArmed,
        )

        val updatedItems = currentItems.map { if (it.id == watchId) updatedItem else it }

        val createdEvent = if (isNewRestockWave) {
            RestockEventRecord(
                id = UUID.randomUUID().toString(),
                watchItemId = updatedItem.id,
                watchTitle = updatedItem.title,
                resolvedOrderUrl = updatedItem.resolvedOrderUrl,
                panelType = updatedItem.panelType,
                priceHint = updatedItem.priceHint,
                previousStatus = RestockStockStatus.OUT_OF_STOCK,
                detectedStatus = RestockStockStatus.IN_STOCK,
                evidenceSummary = analysis.matchedSignal,
                detectedAtEpochMillis = checkedAt,
                isRead = false,
                sourceTopicId = updatedItem.sourceTopicId,
            )
        } else {
            null
        }

        val updatedEvents = if (createdEvent != null) {
            (listOf(createdEvent) + _eventHistoryFlow.value).take(MAX_EVENT_HISTORY)
        } else {
            _eventHistoryFlow.value
        }

        persistLocked(
            RestockStoreSnapshot(
                watchItems = updatedItems,
                events = updatedEvents,
                settings = _settingsFlow.value,
            ),
        )
        createdEvent
    }

    override suspend fun mergeRemoteSnapshot(
        watchStatuses: Map<String, RemoteWatchStatusSnapshot>,
        remoteEvents: List<RestockEventRecord>,
        serverNowEpochMillis: Long,
    ): RemoteSnapshotMergeResult = mutex.withLock {
        ensureDiskLoadedLocked()
        val currentItems = _watchItemsFlow.value
        val nowMillis = clockMillis()
        // Calibrate VPS-to-device clock skew when the remote pull status provides serverNowEpochMillis
        // so a lagging VPS clock never discards fresh remote check results.
        val clockOffsetMs = if (serverNowEpochMillis > 0L) {
            nowMillis - serverNowEpochMillis
        } else {
            0L
        }
        var updatedWatchCount = 0
        val mergedItems = currentItems.map { item ->
            val remote = watchStatuses[item.id] ?: return@map item
            if (remote.lastCheckedEpochMillis <= 0L) return@map item
            val adjustedRemoteCheckedAt = (remote.lastCheckedEpochMillis + clockOffsetMs).coerceAtLeast(1L)
            val adjustedRemoteRestockedAt = if (remote.lastRestockedEpochMillis > 0L) {
                (remote.lastRestockedEpochMillis + clockOffsetMs).coerceAtLeast(1L)
            } else {
                0L
            }
            val effectiveLocalCheckedAt = if (item.lastCheckedEpochMillis > nowMillis + FUTURE_CLOCK_SKEW_TOLERANCE_MS) {
                nowMillis
            } else {
                item.lastCheckedEpochMillis
            }
            if (adjustedRemoteCheckedAt < effectiveLocalCheckedAt) return@map item
            if (item.targetModifiedAtEpochMillis > 0L &&
                adjustedRemoteCheckedAt < item.targetModifiedAtEpochMillis
            ) {
                return@map item
            }
            val mergedLastRestocked = if (adjustedRemoteRestockedAt >= item.targetModifiedAtEpochMillis) {
                maxOf(item.lastRestockedEpochMillis, adjustedRemoteRestockedAt)
            } else {
                item.lastRestockedEpochMillis
            }
            val mergedErrorMessage = if (remote.stockStatus == RestockStockStatus.CHECK_ERROR) {
                remote.lastErrorMessage?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val mergedTitle = resolveUpgradedTitle(
                currentTitle = item.title,
                detectedTitle = remote.detectedTitle,
                resolvedOrderUrl = item.resolvedOrderUrl,
            )
            val mergedPriceHint = item.priceHint.ifBlank { remote.detectedPriceHint?.trim().orEmpty() }
            val mergedPanel = if (item.panelType == MerchantPanelType.GENERIC &&
                remote.panelType != null &&
                remote.panelType != MerchantPanelType.GENERIC
            ) {
                remote.panelType
            } else {
                item.panelType
            }
            val candidate = item.copy(
                title = mergedTitle,
                priceHint = mergedPriceHint,
                panelType = mergedPanel,
                stockStatus = remote.stockStatus,
                alertWaveArmed = remote.alertWaveArmed,
                lastCheckedEpochMillis = adjustedRemoteCheckedAt,
                lastRestockedEpochMillis = mergedLastRestocked,
                consecutiveErrors = remote.consecutiveErrors.coerceAtLeast(0),
                lastErrorMessage = mergedErrorMessage,
                lastEvidenceSummary = remote.lastEvidenceSummary,
            )
            if (candidate != item) {
                updatedWatchCount += 1
            }
            candidate
        }

        val currentEvents = _eventHistoryFlow.value
        val existingEventIds = currentEvents.mapTo(HashSet()) { it.id }
        val newlyAddedEvents = ArrayList<RestockEventRecord>()
        val seenIncomingIds = HashSet<String>()
        for (event in remoteEvents) {
            val cleanId = event.id.trim()
            if (cleanId.isEmpty()) continue
            if (cleanId in existingEventIds) continue
            if (!seenIncomingIds.add(cleanId)) continue
            val adjustedDetectedAt = if (event.detectedAtEpochMillis > 0L) {
                (event.detectedAtEpochMillis + clockOffsetMs).coerceAtLeast(1L)
            } else {
                event.detectedAtEpochMillis
            }
            // Deduplicate the same restock wave when a manual remote check already created a local
            // UUID event shortly before the remote daemon appended its own UUID event to events.jsonl.
            val matchesExistingLocalWave = currentEvents.any { existing ->
                existing.watchItemId == event.watchItemId &&
                    existing.detectedStatus == event.detectedStatus &&
                    urlsEquivalent(existing.resolvedOrderUrl, event.resolvedOrderUrl) &&
                    abs(existing.detectedAtEpochMillis - adjustedDetectedAt) <= REMOTE_EVENT_WAVE_DEDUP_WINDOW_MS
            }
            if (matchesExistingLocalWave) continue
            val normalizedEvent = if (cleanId == event.id && adjustedDetectedAt == event.detectedAtEpochMillis) {
                event
            } else {
                event.copy(
                    id = cleanId,
                    detectedAtEpochMillis = adjustedDetectedAt,
                )
            }
            newlyAddedEvents.add(normalizedEvent)
        }
        newlyAddedEvents.sortByDescending { it.detectedAtEpochMillis }

        val mergedEvents = if (newlyAddedEvents.isEmpty()) {
            currentEvents
        } else {
            (newlyAddedEvents + currentEvents)
                .sortedByDescending { it.detectedAtEpochMillis }
                .take(MAX_EVENT_HISTORY)
        }

        if (updatedWatchCount > 0 || newlyAddedEvents.isNotEmpty()) {
            persistLocked(
                RestockStoreSnapshot(
                    watchItems = mergedItems,
                    events = mergedEvents,
                    settings = _settingsFlow.value,
                ),
            )
        }

        RemoteSnapshotMergeResult(
            updatedWatchCount = updatedWatchCount,
            newlyAddedEvents = newlyAddedEvents,
        )
    }

    override suspend fun markEventRead(eventId: String) {
        mutex.withLock {
            ensureDiskLoadedLocked()
            val current = _eventHistoryFlow.value
            if (current.none { it.id == eventId && !it.isRead }) return
            val updated = current.map { event ->
                if (event.id == eventId) event.copy(isRead = true) else event
            }
            persistLocked(
                RestockStoreSnapshot(
                    watchItems = _watchItemsFlow.value,
                    events = updated,
                    settings = _settingsFlow.value,
                ),
            )
        }
    }

    override suspend fun markAllEventsRead() {
        mutex.withLock {
            ensureDiskLoadedLocked()
            val current = _eventHistoryFlow.value
            if (current.none { !it.isRead }) return
            val updated = current.map { it.copy(isRead = true) }
            persistLocked(
                RestockStoreSnapshot(
                    watchItems = _watchItemsFlow.value,
                    events = updated,
                    settings = _settingsFlow.value,
                ),
            )
        }
    }

    override suspend fun deleteEvent(eventId: String) {
        mutex.withLock {
            ensureDiskLoadedLocked()
            val updated = _eventHistoryFlow.value.filterNot { it.id == eventId }
            if (updated.size == _eventHistoryFlow.value.size) return
            persistLocked(
                RestockStoreSnapshot(
                    watchItems = _watchItemsFlow.value,
                    events = updated,
                    settings = _settingsFlow.value,
                ),
            )
        }
    }

    override suspend fun clearEventHistory() {
        mutex.withLock {
            ensureDiskLoadedLocked()
            if (_eventHistoryFlow.value.isEmpty()) return
            persistLocked(
                RestockStoreSnapshot(
                    watchItems = _watchItemsFlow.value,
                    events = emptyList(),
                    settings = _settingsFlow.value,
                ),
            )
        }
    }

    override suspend fun updateSettings(
        transform: (RestockMonitorSettings) -> RestockMonitorSettings,
    ): RestockMonitorSettings = mutex.withLock {
        ensureDiskLoadedLocked()
        val updated = transform(_settingsFlow.value).normalized()
        if (updated == _settingsFlow.value) return@withLock updated
        persistLocked(
            RestockStoreSnapshot(
                watchItems = _watchItemsFlow.value,
                events = _eventHistoryFlow.value,
                settings = updated,
            ),
        )
        updated
    }

    override suspend fun exportForBackup(): RestockBackupDto = mutex.withLock {
        ensureDiskLoadedLocked()
        RestockBackupDto(
            watchItems = _watchItemsFlow.value,
            settings = _settingsFlow.value,
            remotePushOverride = remotePushOverrideStore?.exportForBackup(),
        )
    }

    override suspend fun restoreFromBackup(
        backup: RestockBackupDto,
        replaceExisting: Boolean,
    ) {
        mutex.withLock {
            ensureDiskLoadedLocked()
            val normalizedIncoming = LinkedHashMap<String, RestockWatchItem>()
            for (raw in backup.watchItems) {
                val resolvedUrl = MerchantLinkDetector.resolveOrderUrl(raw.rawUrl)
                    .ifBlank { raw.resolvedOrderUrl.trim() }
                if (resolvedUrl.isBlank()) continue
                val cleanId = raw.id.trim().ifBlank { UUID.randomUUID().toString() }
                val resolvedPanel = if (raw.panelType == MerchantPanelType.GENERIC) {
                    MerchantLinkDetector.inferPanelTypeFromUrl(resolvedUrl)
                } else {
                    raw.panelType
                }
                val rawSeconds = if (raw.pollIntervalSeconds > 0) {
                    raw.pollIntervalSeconds
                } else {
                    raw.pollIntervalMinutes.coerceAtLeast(RestockWatchItem.MIN_POLL_INTERVAL_MINUTES) * 60
                }
                val clampedSeconds = RestockWatchItem.clampPollIntervalSeconds(
                    seconds = rawSeconds,
                    allowSubMinute = true,
                )
                val syncedMinutes = RestockWatchItem.minutesFromSeconds(clampedSeconds)
                normalizedIncoming[cleanId] = raw.copy(
                    id = cleanId,
                    title = raw.title.trim().ifBlank { "VPS 商品监控" },
                    rawUrl = raw.rawUrl.trim().ifBlank { resolvedUrl },
                    resolvedOrderUrl = resolvedUrl,
                    panelType = resolvedPanel,
                    priceHint = raw.priceHint.trim(),
                    customInStockKeyword = raw.customInStockKeyword.trim(),
                    customOutOfStockKeyword = raw.customOutOfStockKeyword.trim(),
                    pollIntervalMinutes = syncedMinutes,
                    pollIntervalSeconds = clampedSeconds,
                )
            }

            val mergedWatches = if (replaceExisting) {
                normalizedIncoming.values.toList()
            } else {
                val combined = LinkedHashMap<String, RestockWatchItem>()
                _watchItemsFlow.value.forEach { combined[it.id] = it }
                normalizedIncoming.forEach { (id, item) -> combined[id] = item }
                combined.values.toList()
            }

            val remainingIds = mergedWatches.map { it.id }.toSet()
            val nextEvents = if (replaceExisting) {
                _eventHistoryFlow.value.filter { it.watchItemId in remainingIds }
            } else {
                _eventHistoryFlow.value
            }

            val incomingSettings = backup.settings.normalized()
            val nextSettings = if (!replaceExisting &&
                !incomingSettings.cloudHost.enabled &&
                incomingSettings.cloudHost.hostedServerId == null &&
                _settingsFlow.value.cloudHost.enabled
            ) {
                incomingSettings.copy(cloudHost = _settingsFlow.value.cloudHost)
            } else {
                incomingSettings
            }

            persistLocked(
                RestockStoreSnapshot(
                    watchItems = mergedWatches,
                    events = nextEvents,
                    settings = nextSettings,
                ),
            )
            remotePushOverrideStore?.restoreFromBackup(
                backup = backup.remotePushOverride,
                replaceExisting = replaceExisting,
            )
        }
    }

    private suspend fun persistLocked(snapshot: RestockStoreSnapshot) {
        val normalizedSnapshot = snapshot.copy(settings = snapshot.settings.normalized())
        withContext(ioDispatcher) {
            writeSnapshotAtomic(normalizedSnapshot)
        }
        _watchItemsFlow.value = normalizedSnapshot.watchItems
        _eventHistoryFlow.value = normalizedSnapshot.events
        _settingsFlow.value = normalizedSnapshot.settings
    }

    private fun readSnapshotFromDiskSync(): RestockStoreSnapshot {
        if (!storeFile.isFile) return RestockStoreSnapshot()
        val raw = runCatching { storeFile.readText(Charsets.UTF_8) }.getOrNull()
            ?: return RestockStoreSnapshot()
        if (raw.isBlank()) return RestockStoreSnapshot()
        return runCatching {
            val decoded = json.decodeFromString<RestockStoreSnapshot>(raw)
            decoded.copy(
                watchItems = decoded.watchItems.map { it.normalizedPollInterval(allowSubMinute = true) },
                settings = decoded.settings.normalized(),
            )
        }.getOrElse {
            preserveCorruptStoreBackup()
            RestockStoreSnapshot()
        }
    }

    private fun preserveCorruptStoreBackup() {
        runCatching {
            val parent = storeFile.parentFile ?: File(".")
            val backupFile = File(parent, "${storeFile.name}.corrupt")
            storeFile.copyTo(backupFile, overwrite = true)
        }
    }

    private fun writeSnapshotAtomic(snapshot: RestockStoreSnapshot) {
        val parent = storeFile.parentFile ?: File(".")
        if (!parent.exists()) {
            parent.mkdirs()
        }
        val payloadBytes = json.encodeToString(snapshot).toByteArray(Charsets.UTF_8)
        val tempPrefix = if (storeFile.name.length >= 3) "${storeFile.name}." else "restock_store."
        val tempFile = File.createTempFile(tempPrefix, ".tmp", parent)
        try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(payloadBytes)
                fos.fd.sync()
            }
            if (!tempFile.renameTo(storeFile)) {
                // Fallback for filesystems where renameTo cannot replace an existing target
                FileOutputStream(storeFile).use { fos ->
                    fos.write(payloadBytes)
                    fos.fd.sync()
                }
            }
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun resolveUpgradedTitle(
        currentTitle: String,
        detectedTitle: String?,
        resolvedOrderUrl: String,
    ): String {
        val cleanCurrent = currentTitle.trim()
        val cleanDetected = detectedTitle?.trim().orEmpty()
        val currentIsPlaceholder = cleanCurrent.isEmpty() ||
            cleanCurrent == DEFAULT_WATCH_TITLE ||
            isHostFallbackTitle(cleanCurrent, resolvedOrderUrl)
        if (currentIsPlaceholder &&
            cleanDetected.isNotEmpty() &&
            cleanDetected != DEFAULT_WATCH_TITLE &&
            !isHostFallbackTitle(cleanDetected, resolvedOrderUrl)
        ) {
            return cleanDetected
        }
        return cleanCurrent.ifBlank { cleanDetected.ifBlank { DEFAULT_WATCH_TITLE } }
    }

    private fun isHostFallbackTitle(title: String, url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()?.removePrefix("www.").orEmpty()
        if (host.isEmpty()) return false
        return title.equals("$host VPS", ignoreCase = true) || title.equals(host, ignoreCase = true)
    }

    private fun urlsEquivalent(a: String, b: String): Boolean {
        val trimmedA = a.trim()
        val trimmedB = b.trim()
        if (trimmedA == trimmedB) return true
        val uriA = runCatching { URI(trimmedA) }.getOrNull()
        val uriB = runCatching { URI(trimmedB) }.getOrNull()
        if (uriA == null || uriB == null) return trimmedA == trimmedB
        val schemeMatch = uriA.scheme.orEmpty().equals(uriB.scheme.orEmpty(), ignoreCase = true)
        val hostMatch = uriA.host.orEmpty().equals(uriB.host.orEmpty(), ignoreCase = true)
        val portMatch = uriA.port == uriB.port
        val pathA = uriA.rawPath.orEmpty().ifEmpty { "/" }
        val pathB = uriB.rawPath.orEmpty().ifEmpty { "/" }
        return schemeMatch && hostMatch && portMatch &&
            pathA == pathB &&
            uriA.rawQuery == uriB.rawQuery &&
            uriA.rawFragment == uriB.rawFragment
    }

    companion object {
        const val STORE_FILE_NAME = "restock_monitor_store.json"
        const val MAX_EVENT_HISTORY = 200
        private const val DEFAULT_WATCH_TITLE = "VPS 商品监控"
        private const val FUTURE_CLOCK_SKEW_TOLERANCE_MS = 60_000L
        private const val REMOTE_EVENT_WAVE_DEDUP_WINDOW_MS = 90_000L
    }
}
