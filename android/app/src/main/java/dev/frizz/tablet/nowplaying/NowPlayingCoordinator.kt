package dev.frizz.tablet.nowplaying

import android.content.Context
import android.os.SystemClock
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.lyrics.FileLyricsStore
import dev.frizz.tablet.lyrics.LyricsEngine
import dev.frizz.tablet.lyrics.LyricsHost
import dev.frizz.tablet.lyrics.LyricsQuery
import dev.frizz.tablet.lyrics.LyricsRepository
import dev.frizz.tablet.lyrics.LyricsState
import dev.frizz.tablet.lyrics.LyricsToolResult
import dev.frizz.tablet.lyrics.LyricsTrack
import dev.frizz.tablet.lyrics.LyricsVisibility
import dev.frizz.tablet.lyrics.OkLrcApi
import dev.frizz.tablet.net.UiCard
import dev.frizz.tablet.service.AssistantState
import dev.frizz.tablet.service.UiBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Wires the media sessions, the lyrics lookup and the home-screen card together. Owned by the AssistantController.
 * Lyric text only ever flows engine -> [NowPlayingBus] -> the lyrics screen: never logged, never sent to Gemini or the hub.
 */
class NowPlayingCoordinator(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsStore,
) : LyricsHost, NowPlayingActions {
    val tracker = NowPlayingTracker(clock = { SystemClock.elapsedRealtime() }, ownPackage = ctx.packageName)
    private val placeholder = HubPlaceholder { SystemClock.elapsedRealtime() }
    private val repo = LyricsRepository(OkLrcApi(), FileLyricsStore(File(ctx.cacheDir, "lyrics")), { System.currentTimeMillis() })
    private val engine = LyricsEngine(scope, repo)
    private val visibility = LyricsVisibility { settings.current.lyricsAuto }
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private val watcher = MediaSessionWatcher(ctx, tracker) { kick.trySend(Unit) }
    private var jobs = ArrayList<Job>()
    @Volatile private var started = false
    @Volatile private var listenerConnected = false
    private var published: UiCard? = null

    fun start() {
        if (started) return
        started = true
        NowPlayingBus.actions = this
        NowPlayingBus.access.value = NotificationAccess.isEnabled(ctx)
        watcher.start()
        jobs += scope.launch { tracker.state.collect { onData(it) } }
        jobs += scope.launch { engine.state.collect { NowPlayingBus.lyrics.value = it; evaluateAuto() } }
        jobs += scope.launch { visibility.visible.collect { NowPlayingBus.lyricsOpen.value = it; updateWanted(immediate = it) } }
        jobs += scope.launch { settings.flow.map { it.lyricsAuto }.distinctUntilChanged().collect { updateWanted(false); evaluateAuto() } }
        jobs += scope.launch {
            AssistantState.state.map { Triple(it.card, it.screen != null, it.alarmRinging || it.reminder != null) }.distinctUntilChanged()
                .collect { ensureCard() }
        }
        jobs += scope.launch { NowPlayingBus.listenerEvents.collect { listenerConnected = it; refreshAccess(rebind = false); watcher.refresh() } }
        // time-based changes: expiry, art grace, placeholder TTL, plus a periodic re-sync of the media sessions
        jobs += scope.launch {
            var lastResync = SystemClock.elapsedRealtime()
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                var wait = 30_000L
                tracker.nextDeadline()?.let { wait = minOf(wait, (it - now).coerceAtLeast(50)) }
                placeholder.deadline()?.let { wait = minOf(wait, (it - now).coerceAtLeast(50)) }
                withTimeoutOrNull(wait) { kick.receive() }
                tracker.tick()
                ensureCard()
                val t = SystemClock.elapsedRealtime()
                if (t - lastResync >= (if (tracker.state.value != null) 20_000L else 60_000L)) {
                    lastResync = t
                    refreshAccess(rebind = true)
                    watcher.resync()
                }
            }
        }
    }

    fun shutdown() {
        started = false
        jobs.forEach { it.cancel() }; jobs.clear()
        watcher.stop()
        if (NowPlayingBus.actions === this) NowPlayingBus.actions = null
        NowPlayingBus.data.value = null; NowPlayingBus.lyrics.value = LyricsState.None; NowPlayingBus.lyricsOpen.value = false
        ArtRegistry.clear()
    }

    /** UI came back (onResume): the user may just have granted or revoked access. */
    fun onUiResumed() {
        val was = NowPlayingBus.access.value
        refreshAccess(rebind = true)
        if (NowPlayingBus.access.value != was) watcher.refresh() else watcher.resync()
    }

    private fun refreshAccess(rebind: Boolean) {
        val on = NotificationAccess.isEnabled(ctx)
        NowPlayingBus.access.value = on
        // enabled in Settings but the system has not (re)bound the listener: ask for it (harmless otherwise)
        if (on && rebind && !listenerConnected) NotificationAccess.requestRebind(ctx)
    }

    // ---- hub card ----------------------------------------------------------------------------------------

    /** The hub's now_playing card: a placeholder at best. */
    fun onHubCard(card: UiCard) {
        placeholder.onCard(card, liveExists = tracker.state.value != null)
        ensureCard()
    }

    fun clearHubCard() { placeholder.clear(); ensureCard() }

    // ---- state plumbing ------------------------------------------------------------------------------------

    private fun onData(d: NowPlayingData?) {
        NowPlayingBus.data.value = d
        visibility.onEpoch(d?.epoch)
        engine.setTrack(d?.track?.let { t ->
            LyricsTrack(t.key, LyricsQuery(t.title, t.artist, t.album, t.durationMs), t.music)
        })
        updateWanted(false)
        ensureCard()
        evaluateAuto()
    }

    private fun updateWanted(immediate: Boolean) {
        engine.setWanted(settings.current.lyricsAuto || visibility.visible.value, immediate)
    }

    private fun contextFree(): Boolean {
        val s = AssistantState.state.value
        return s.screen == null && !s.alarmRinging && s.reminder == null
    }

    private fun evaluateAuto() {
        val d = tracker.state.value ?: return
        val st = engine.state.value
        val ready = st is LyricsState.Ready && st.key == d.track.key
        visibility.evaluateAuto(d.status == Status.PLAYING, ready, d.track.key, contextFree())
    }

    /** Keeps AssistantState.card in step with the session (or the placeholder) without ever fighting another card. */
    @Synchronized
    private fun ensureCard() {
        val live = tracker.state.value
        val want: UiCard? = if (live != null) NowPlayingCards.liveCard(live) else placeholder.visible(false)
        if (live != null) placeholder.visible(true)
        AssistantState.update { st ->
            val cur = st.card
            when {
                want == null -> if (cur != null && cur == published) st.copy(card = null) else st     // only what we put there
                cur == null || cur.type == "now_playing" -> if (cur == want) st else st.copy(card = want)
                else -> st
            }
        }
        published = want
    }

    // ---- UI actions / tool ---------------------------------------------------------------------------------

    override fun openLyrics() { visibility.open(); updateWanted(true) }
    override fun closeLyrics() { visibility.close() }

    override suspend fun showLyrics(on: Boolean): LyricsToolResult {
        if (!on) { visibility.close(); return LyricsToolResult.Hidden }
        if (!NotificationAccess.isEnabled(ctx)) return LyricsToolResult.NoAccess
        val d = tracker.state.value ?: return LyricsToolResult.NothingPlaying
        if (!d.track.music) return LyricsToolResult.NoLyrics
        visibility.open(); updateWanted(true)
        val key = d.track.key
        fun keyOf(s: LyricsState) = when (s) {
            is LyricsState.Ready -> s.key; is LyricsState.Loading -> s.key; is LyricsState.NotFound -> s.key
            is LyricsState.Instrumental -> s.key; is LyricsState.Failed -> s.key; LyricsState.None -> null
        }
        val res = withTimeoutOrNull(4_000) { engine.state.first { keyOf(it) == key && it !is LyricsState.Loading } }
        return when (res) {
            is LyricsState.Ready -> {
                if (AssistantState.state.value.screen != null) UiBus.handler?.dismissScreen()
                LyricsToolResult.Shown(synced = res.lyrics.hasSynced && tracker.state.value?.clock?.syncable == true)
            }
            null -> LyricsToolResult.Shown(synced = false)          // still loading: the screen fills in when it arrives
            else -> { visibility.close(); LyricsToolResult.NoLyrics }
        }
    }
}
