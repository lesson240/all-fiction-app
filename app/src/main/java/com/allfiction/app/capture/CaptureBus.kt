package com.allfiction.app.capture

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** 캡처 서비스 → 화면으로 전달하는 상태 */
data class CaptureSnapshot(
    val running: Boolean = false,
    val gameForeground: Boolean = false,
    val usageAccess: Boolean = true,
    val recordingVideo: Boolean = false,
    val thermalThrottled: Boolean = false,
    val matchId: String? = null,
    val rmsDb: Float = AudioSpikeDetector.MIN_DB,
    val baselineDb: Float = AudioSpikeDetector.MIN_DB,
    val markersThisMatch: Int = 0,
    val clipsSavedThisMatch: Int = 0,
    val matchElapsedSec: Long = 0,
    val videoSize: String? = null,
    val ringSeconds: Int = 0,
    val ringMegabytes: Int = 0,
    val lastMessage: String? = null,
    val error: String? = null,
)

object CaptureBus {
    private val _state = MutableStateFlow(CaptureSnapshot())
    val state: StateFlow<CaptureSnapshot> = _state
    fun update(block: (CaptureSnapshot) -> CaptureSnapshot) = _state.update(block)
}
