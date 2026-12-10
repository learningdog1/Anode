package com.nodeseek.app.domain.restock

import com.nodeseek.app.domain.radar.InAppMessagePopup
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Coordinates foreground fast-polling, on-demand URL probing, single/batch manual inspection,
 * and WorkManager background poll passes for the VPS restock monitor.
 */
interface RestockMonitorController {
    val runtimeStatus: StateFlow<RestockRuntimeStatus>
    val inAppPopupEvents: Flow<InAppMessagePopup>
        get() = emptyFlow()

    fun start()
    fun stop()
    fun onForegroundChanged(inForeground: Boolean)
    fun triggerImmediateCheckAll()
    fun triggerCheckSingle(watchId: String)

    /**
     * One-shot live probe of an arbitrary product/order URL for UI preview without persisting.
     */
    suspend fun probeUrl(
        rawUrl: String,
        customInStockKeyword: String = "",
        customOutOfStockKeyword: String = "",
    ): StockAnalysisResult

    /**
     * Immediately inspects a single watch item, updates repository state, and dispatches
     * a high-priority heads-up notification if a new restock wave occurred.
     */
    suspend fun checkWatchNow(watchId: String): StockAnalysisResult?

    /**
     * Immediately inspects all enabled (or all) watch items.
     */
    suspend fun checkAllNow(onlyEnabled: Boolean = true): List<StockAnalysisResult>

    /**
     * Tests connectivity against a draft or saved [FlareSolverrConfig] without mutating persisted settings.
     */
    suspend fun testFlareSolverrConnection(config: FlareSolverrConfig): FlareSolverrPingResult =
        FlareSolverrPingResult(ok = false, detail = "当前不支持连接测试")

    /**
     * Executes a serialized background check pass intended for WorkManager execution.
     */
    suspend fun runBackgroundPollPass(): RestockBackgroundPollOutcome
}
