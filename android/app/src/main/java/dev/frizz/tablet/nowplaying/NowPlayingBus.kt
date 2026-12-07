package dev.frizz.tablet.nowplaying

import dev.frizz.tablet.lyrics.LyricsState
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the composables may ask of the now-playing / lyrics machinery. Implemented by [NowPlayingCoordinator]. */
interface NowPlayingActions {
    fun openLyrics()
    fun closeLyrics()
}

/**
 * Process-wide hook between the coordinator (service scope) and the UI, same pattern as AssistantState / UiBus.
 * Kept separate from UiState so a position or lyric change never recomposes the whole home screen.
 */
object NowPlayingBus {
    @Volatile var actions: NowPlayingActions? = null

    /** The track from the media session (null = nothing playing, or no access). */
    val data = MutableStateFlow<NowPlayingData?>(null)
    val lyrics = MutableStateFlow<LyricsState>(LyricsState.None)
    val lyricsOpen = MutableStateFlow(false)
    /** Notification access granted (media sessions readable). */
    val access = MutableStateFlow(false)
    /** Listener service connected (true) / disconnected (false). */
    val listenerEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 8)

    @Suppress("unused") val dataFlow: StateFlow<NowPlayingData?> get() = data
}
