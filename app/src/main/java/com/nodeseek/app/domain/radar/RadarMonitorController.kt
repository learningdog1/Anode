package com.nodeseek.app.domain.radar

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

interface RadarMonitorController {
    val runtimeStatus: StateFlow<RadarRuntimeStatus>
    val inAppPopupEvents: Flow<InAppMessagePopup>
        get() = emptyFlow()

    fun start()
    fun stop()
    fun onForegroundChanged(inForeground: Boolean)
    fun triggerImmediateCheck()
    suspend fun runBackgroundPollPass(): RadarBackgroundPollOutcome
}
