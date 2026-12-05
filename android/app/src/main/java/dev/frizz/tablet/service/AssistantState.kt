package dev.frizz.tablet.service

import dev.frizz.tablet.net.UiCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class Phase { IDLE, CONNECTING, LISTENING, THINKING, SPEAKING, ERROR }

data class TimerInfo(val id: Int, val label: String, val endAtMs: Long, val totalSec: Int)

data class UiState(
    val phase: Phase = Phase.IDLE,
    val serviceRunning: Boolean = false,
    val wakeWordActive: Boolean = false,
    val wakeWordLabel: String = "",
    val status: String = "",
    val error: String? = null,
    val inputText: String = "",
    val outputText: String = "",
    val card: UiCard? = null,
    val timers: List<TimerInfo> = emptyList(),
    val alarmRinging: Boolean = false,
    val micLevel: Float = 0f,
    /** Window brightness 0..1 requested by set_brightness when WRITE_SETTINGS isn't granted; null = default. */
    val windowBrightness: Float? = null,
    val hubReachable: Boolean? = null,
)

/** Process-wide state holder: the service writes, the UI collects. */
object AssistantState {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()
    fun update(f: (UiState) -> UiState) = _state.update(f)
}
