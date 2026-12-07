package dev.frizz.tablet.lyrics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface LyricsState {
    /** No song, not music, or nobody asked for lyrics (no lookup is made then). */
    data object None : LyricsState
    data class Loading(val key: String) : LyricsState
    data class Ready(val key: String, val lyrics: Lyrics) : LyricsState
    data class Instrumental(val key: String) : LyricsState
    data class NotFound(val key: String) : LyricsState
    /** Network trouble after the retries (back-off still applies to the next try). */
    data class Failed(val key: String) : LyricsState
}

/** The song the lyrics are for. Only [query] (title, artist, album, seconds) ever leaves the device. */
data class LyricsTrack(val key: String, val query: LyricsQuery, val music: Boolean)

/**
 * One lookup per track: waits [settleMs] after a track change (skipping through songs costs nothing), ignores any response
 * that arrives after the track has changed, retries failures with the repository's back-off, and does nothing unless lyrics
 * are wanted (auto-show on, or asked for).
 */
class LyricsEngine(
    private val scope: CoroutineScope,
    private val repo: LyricsRepository,
    private val settleMs: Long = 1000,
    private val maxRetries: Int = 3,
) {
    private val _state = MutableStateFlow<LyricsState>(LyricsState.None)
    val state: StateFlow<LyricsState> = _state.asStateFlow()

    private var track: LyricsTrack? = null
    private var wanted = false
    private var job: Job? = null
    private var jobKey: String? = null
    private var generation = 0

    @Synchronized
    fun setTrack(t: LyricsTrack?) {
        val old = track
        track = t
        if (old?.key != t?.key) {
            generation++
            job?.cancel(); job = null; jobKey = null
            _state.value = LyricsState.None
        }
        refresh(immediate = false)
    }

    /** [immediate] = the user asked: no settle delay. */
    @Synchronized
    fun setWanted(w: Boolean, immediate: Boolean = false) {
        wanted = w
        refresh(immediate)
    }

    private fun stateKey(s: LyricsState): String? = when (s) {
        is LyricsState.Loading -> s.key; is LyricsState.Ready -> s.key; is LyricsState.Instrumental -> s.key
        is LyricsState.NotFound -> s.key; is LyricsState.Failed -> s.key; LyricsState.None -> null
    }

    private fun refresh(immediate: Boolean) {
        val t = track
        if (t == null || !t.music || t.query.title.isBlank()) { generation++; job?.cancel(); job = null; jobKey = null; _state.value = LyricsState.None; return }
        if (!wanted) return
        val cur = _state.value
        if (stateKey(cur) == t.key && cur !is LyricsState.Failed) return
        if (job?.isActive == true && jobKey == t.key) return
        start(t, immediate)
    }

    private fun start(t: LyricsTrack, immediate: Boolean) {
        val gen = ++generation
        jobKey = t.key
        _state.value = LyricsState.Loading(t.key)
        job = scope.launch {
            try {
                if (!immediate) delay(settleMs)
                var attempt = 0
                while (true) {
                    val res = repo.lookup(t.query)
                    if (gen != generation) return@launch          // the song changed while we waited: drop the answer
                    when (res) {
                        is LookupResult.Found -> { _state.value = LyricsState.Ready(t.key, res.lyrics); return@launch }
                        LookupResult.Instrumental -> { _state.value = LyricsState.Instrumental(t.key); return@launch }
                        LookupResult.NotFound -> { _state.value = LyricsState.NotFound(t.key); return@launch }
                        is LookupResult.Failed -> {
                            if (++attempt > maxRetries) { _state.value = LyricsState.Failed(t.key); return@launch }
                            delay(res.retryAfterMs)
                            if (gen != generation) return@launch
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (gen == generation) _state.value = LyricsState.Failed(t.key) }
        }
    }
}

/**
 * Whether the lyrics screen is open. Rules: auto-open (setting on) once per song when lyrics were found while music plays;
 * a user close (or "hide" by voice) keeps them closed until they are asked for again or a new listening session starts
 * (music starting after nothing was showing: NOT a pause for a conversation); everything resets when the song row is gone.
 */
class LyricsVisibility(private val autoEnabled: () -> Boolean) {
    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()
    private var dismissed = false
    private var lastEpoch: Int? = null
    private var autoDoneKey: String? = null

    @Synchronized
    fun onEpoch(epoch: Int?) {
        if (epoch == null) { _visible.value = false; lastEpoch = null; return }
        if (epoch != lastEpoch) { dismissed = false; autoDoneKey = null; lastEpoch = epoch }
    }

    /** Returns true if it just opened by itself. [contextFree] = nothing else (video, article, panel, app, alert) is on screen. */
    @Synchronized
    fun evaluateAuto(playing: Boolean, lyricsReady: Boolean, key: String?, contextFree: Boolean): Boolean {
        if (key == null || _visible.value || dismissed || !playing || !lyricsReady || !contextFree || autoDoneKey == key || !autoEnabled()) return false
        _visible.value = true; autoDoneKey = key
        return true
    }

    @Synchronized fun open() { dismissed = false; _visible.value = true }
    @Synchronized fun close() { dismissed = true; _visible.value = false }
}
