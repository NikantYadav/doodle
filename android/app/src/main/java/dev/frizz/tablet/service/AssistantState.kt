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
    /** Window brightness 0..1 requested by set_brightness when WRITE_SETTINGS isn't granted; null = default. */
    val windowBrightness: Float? = null,
    val hubReachable: Boolean? = null,
    /** Spoken text of a hub reminder that is currently on screen (full-screen alert until dismissed). */
    val reminder: String? = null,
    val weather: Weather? = null,
)

/** Home-screen weather glance (from the hub tool get_weather, cached ~30 min). */
data class Weather(val tempC: Int, val condition: String, val highC: Int?, val lowC: Int?, val location: String, val fetchedAt: Long)

/** Process-wide state holder: the service writes, the UI collects. */
object AssistantState {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** Audio RMS levels (0..1), kept OUT of [UiState] so ~30 updates/s never recompose the screen; the orb reads them per frame. */
    val micLevel = MutableStateFlow(0f)
    val outLevel = MutableStateFlow(0f)

    fun update(f: (UiState) -> UiState) = _state.update(f)
}
