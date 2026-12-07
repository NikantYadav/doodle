package dev.frizz.tablet.service

import dev.frizz.tablet.apps.PinnedApp
import dev.frizz.tablet.net.Panel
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
    /** Full-screen thing on top of the home screen (video, article, web page, panel, generated app); null = home. */
    val screen: Screen? = null,
    val pinnedPanels: List<Panel> = emptyList(),
    val pinnedApps: List<PinnedApp> = emptyList(),
    val guest: Boolean = false,
    /** True while the on-screen video is playing (reported by the player). */
    val videoPlaying: Boolean = false,
) {
    /** Night mode must not cover any of these. */
    val screenOpen: Boolean get() = screen != null
}

/** Full-screen content. [nonce] changes when the same content is re-opened so players restart. */
sealed interface Screen {
    data class Video(val videoId: String, val title: String, val subtitle: String, val image: String?, val fullscreen: Boolean = false, val nonce: Long = 0) : Screen
    data class Article(val title: String, val subtitle: String, val image: String?, val url: String?, val text: String) : Screen
    data class Web(val url: String, val title: String) : Screen
    data class PanelView(val panel: Panel, val updatedAt: Long = 0) : Screen

    /**
     * A generated app. [html] null = still building (nothing to show yet). [building] with html present = an edit is being
     * generated while the old version stays visible. [version] changes when new html arrives (the WebView is reloaded).
     */
    data class AppView(
        val id: String, val title: String, val emoji: String, val html: String?, val version: Int,
        val stateJson: String?, val building: Boolean, val error: String? = null,
    ) : Screen
}

/** Hub-side timings of the last session start, shown in Settings > About. All values are ms since the wake event. */
data class SessionTimings(
    val at: Long = 0,
    /** null = the prefetched session was used. */
    val fetchMs: Long? = null,
    val cached: Boolean = false,
    val socketOpenMs: Long? = null,
    val setupCompleteMs: Long? = null,
    val firstAudioMs: Long? = null,
    val serverTiming: String? = null,
) {
    fun summary(): String = buildString {
        append("session ").append(if (cached) "cached" else "fetch ${fetchMs ?: "?"} ms")
        append(" | socket ${socketOpenMs ?: "-"} ms | setupComplete ${setupCompleteMs ?: "-"} ms | first audio ${firstAudioMs ?: "-"} ms")
    }
}

/** Home-screen weather glance (from the hub tool get_weather, cached ~30 min). */
data class Weather(val tempC: Int, val condition: String, val highC: Int?, val lowC: Int?, val location: String, val fetchedAt: Long)

/** Process-wide state holder: the service writes, the UI collects. */
object AssistantState {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** Audio RMS levels (0..1), kept OUT of [UiState] so ~30 updates/s never recompose the screen; the orb reads them per frame. */
    val micLevel = MutableStateFlow(0f)
    val outLevel = MutableStateFlow(0f)

    /** Last session start timings (null until a session ran). */
    val timings = MutableStateFlow<SessionTimings?>(null)

    fun update(f: (UiState) -> UiState) = _state.update(f)
}
