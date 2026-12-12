package com.nodeseek.app.domain.restock

import com.nodeseek.app.domain.backup.RestockBackupDto
import kotlinx.coroutines.flow.StateFlow

/**
 * Persistent thread-safe repository for VPS restock watch items, restock wave event history,
 * and monitor polling preferences.
 */
interface RestockRepository {
    val watchItemsFlow: StateFlow<List<RestockWatchItem>>
    val eventHistoryFlow: StateFlow<List<RestockEventRecord>>
    val settingsFlow: StateFlow<RestockMonitorSettings>

    suspend fun getWatchItemsSnapshot(): List<RestockWatchItem>
    suspend fun getEventHistorySnapshot(): List<RestockEventRecord>
    suspend fun getSettingsSnapshot(): RestockMonitorSettings

    suspend fun addOrUpdateWatch(item: RestockWatchItem): RestockWatchItem
    suspend fun removeWatch(id: String)
    suspend fun setWatchEnabled(id: String, enabled: Boolean)
    suspend fun updateWatchPollInterval(id: String, intervalMinutes: Int)

    /**
     * Updates a watch item's polling interval in seconds (`30..3600` when cloud hosting is enabled,
     * `60..3600` in local-only mode) and keeps [RestockWatchItem.pollIntervalMinutes] synchronized.
     */
    suspend fun updateWatchPollIntervalSeconds(id: String, intervalSeconds: Int) {
        updateWatchPollInterval(id, RestockWatchItem.minutesFromSeconds(intervalSeconds))
    }

    /**
     * Atomically applies a page check result to [watchId] and enforces restock wave deduplication:
     * returns a newly persisted [RestockEventRecord] if and only if the watch transitioned into
     * [RestockStockStatus.IN_STOCK] while armed (after having been [RestockStockStatus.OUT_OF_STOCK]),
     * then disarms the wave until [RestockStockStatus.OUT_OF_STOCK] is observed again.
     */
    suspend fun recordCheckResult(
        watchId: String,
        analysis: StockAnalysisResult,
    ): RestockEventRecord?

    /**
     * Atomically merges runtime status pulled from a remote VPS restock daemon and prepends/deduplicates
     * remote restock wave [RestockEventRecord]s by [RestockEventRecord.id].
     *
     * Local rule configuration fields (URL, title, keywords, panel type, polling interval, enabled flag)
     * are always preserved, and stale remote check timestamps older than a local target edit or a newer
     * local check are ignored.
     */
    suspend fun mergeRemoteSnapshot(
        watchStatuses: Map<String, RemoteWatchStatusSnapshot>,
        remoteEvents: List<RestockEventRecord> = emptyList(),
        serverNowEpochMillis: Long = 0L,
    ): RemoteSnapshotMergeResult = RemoteSnapshotMergeResult()

    suspend fun markEventRead(eventId: String)
    suspend fun markAllEventsRead()
    suspend fun deleteEvent(eventId: String)
    suspend fun clearEventHistory()

    suspend fun updateSettings(
        transform: (RestockMonitorSettings) -> RestockMonitorSettings,
    ): RestockMonitorSettings

    /**
     * Exports restock watch rules and monitor settings for encrypted full backup v2.
     */
    suspend fun exportForBackup(): RestockBackupDto = RestockBackupDto()

    /**
     * Restores restock watch rules and monitor settings from an encrypted full backup v2 payload.
     */
    suspend fun restoreFromBackup(
        backup: RestockBackupDto,
        replaceExisting: Boolean,
    ) = Unit
}
