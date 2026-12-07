package dev.frizz.tablet.nowplaying

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure state machine over media-session snapshots (no Android classes, injectable clock). The platform adapter feeds it
 * [onSession] / [onSessionGone] / [syncSessions]; whoever drives it calls [tick] at [nextDeadline]. The media session is
 * the single source of truth: title, artist, artwork, tint, duration and the position clock always come from ONE session
 * and change together.
 */
class NowPlayingTracker(
    private val clock: () -> Long,
    private val ownPackage: String = "",
    private val cfg: Config = Config(),
) {
    data class Config(
        /** A paused track disappears after this long. */
        val pauseExpiryMs: Long = 5 * 60_000L,
        /** A session that vanished (app killed, stopped) stays visible this long, so a restart does not blink. */
        val goneGraceMs: Long = 10_000L,
        /** Same for STOPPED / NONE (players report it briefly between tracks). */
        val endedGraceMs: Long = 10_000L,
        /** After a track change, art identical to the previous track's art (of another album) is held back this long. */
        val artGraceMs: Long = 2_500L,
        /** A position update older than the track change by more than this belongs to the previous track. */
        val staleToleranceMs: Long = 1_500L,
        /** If no fresh position arrives within this long after a change, stop pretending to be synced. */
        val staleGiveUpMs: Long = 4_000L,
    )

    private class Sess(val id: String, val pkg: String) {
        var key: String? = null
        var mediaId: String? = null
        var title = ""
        var artist = ""
        var album = ""
        var durationMs = 0L
        var art: Artwork? = null
        var latestArt: Artwork? = null
        var prevArtId: String? = null
        var prevAlbum: String = ""
        var trackChangedAt: Long? = null
        var state: PlayState? = null
        var posMs = -1L
        var posAt = 0L
        var speed = 1f
        var remote = false
        var pausedSince: Long? = null
        var endedSince: Long? = null
        var goneAt: Long? = null
        var activeSince = 0L
        var lastEventAt = 0L
    }

    private val sessions = LinkedHashMap<String, Sess>()
    private var selectedId: String? = null
    private var epoch = 0
    private val _state = MutableStateFlow<NowPlayingData?>(null)
    val state: StateFlow<NowPlayingData?> = _state.asStateFlow()

    // ---- input ---------------------------------------------------------------------------------------------

    @Synchronized
    fun onSession(snap: SessionSnapshot) {
        if (ownPackage.isNotEmpty() && snap.pkg == ownPackage) return
        val now = clock()
        val s = sessions.getOrPut(snap.sessionId) { Sess(snap.sessionId, snap.pkg) }
        s.goneAt = null
        s.lastEventAt = now
        if (!snap.title.isNullOrBlank()) applyMetadata(s, snap, now)
        applyPlayback(s, snap, now)
        publish(now)
    }

    @Synchronized
    fun onSessionGone(id: String) {
        val s = sessions[id] ?: return
        if (s.goneAt == null) s.goneAt = clock()
        publish(clock())
    }

    /** The complete list of live session ids: any known session missing from it has gone away. */
    @Synchronized
    fun syncSessions(liveIds: Set<String>) {
        val now = clock()
        sessions.values.forEach { if (it.id !in liveIds && it.goneAt == null) it.goneAt = now }
        publish(now)
    }

    @Synchronized
    fun tick() = publish(clock())

    @Synchronized
    fun reset() {
        sessions.clear(); selectedId = null
        _state.value = null
    }

    /** Elapsed-realtime moment at which something time-based changes next (expiry, art grace, stale position), or null. */
    @Synchronized
    fun nextDeadline(): Long? {
        var best: Long? = null
        fun offer(t: Long?) { if (t != null && (best == null || t < best!!)) best = t }
        for (s in sessions.values) {
            if (s.key == null) continue
            s.goneAt?.let { offer(it + cfg.goneGraceMs) }
            s.endedSince?.let { offer(it + cfg.endedGraceMs) }
            s.pausedSince?.let { offer(it + cfg.pauseExpiryMs) }
            val ch = s.trackChangedAt
            if (ch != null) {
                if (s.art == null && s.latestArt != null) offer(ch + cfg.artGraceMs)
                offer(ch + cfg.staleGiveUpMs)
            }
        }
        return best
    }

    // ---- internals -----------------------------------------------------------------------------------------

    private fun keyOf(snap: SessionSnapshot): String {
        val id = snap.mediaId?.trim().orEmpty()
        return if (id.isNotEmpty()) "${snap.pkg}|$id"
        else "${snap.pkg}|${snap.title.orEmpty().trim().lowercase()}|${snap.artist.orEmpty().trim().lowercase()}|${snap.album.orEmpty().trim().lowercase()}"
    }

    private fun applyMetadata(s: Sess, snap: SessionSnapshot, now: Long) {
        val key = keyOf(snap)
        if (s.key != key) {
            if (s.key != null) {
                // A real track change on a session we were already watching: forget everything of the old track.
                s.prevArtId = (s.art ?: s.latestArt)?.id
                s.prevAlbum = s.album
                s.trackChangedAt = now
            } else { s.prevArtId = null; s.prevAlbum = ""; s.trackChangedAt = null }
            s.art = null; s.latestArt = null; s.durationMs = 0
            s.key = key
        }
        s.mediaId = snap.mediaId?.trim()?.takeIf { it.isNotEmpty() }
        s.title = snap.title.orEmpty().trim()
        s.artist = snap.artist.orEmpty().trim()
        s.album = snap.album.orEmpty().trim()
        if (snap.durationMs > 0) s.durationMs = snap.durationMs
        offerArt(s, snap.art, now)
    }

    private fun sameAlbum(s: Sess) = s.album.isNotBlank() && s.album.equals(s.prevAlbum, ignoreCase = true)

    private fun offerArt(s: Sess, a: Artwork?, now: Long) {
        if (a == null) return
        s.latestArt = a
        if (s.art?.id == a.id) { s.art = a; return }
        val ch = s.trackChangedAt
        val staleFromPrevious = ch != null && a.id == s.prevArtId && !sameAlbum(s) && now - ch < cfg.artGraceMs
        if (!staleFromPrevious) s.art = a
    }

    private fun applyPlayback(s: Sess, snap: SessionSnapshot, now: Long) {
        // An older position than the one we already have (same state) is a late callback: keep what is newer.
        if (snap.positionUpdatedAt != 0L && s.posAt != 0L && snap.positionUpdatedAt < s.posAt && snap.state == s.state) return
        val prev = s.state
        if (snap.state != prev) {
            s.pausedSince = null; s.endedSince = null
            when (snap.state) {
                PlayState.PAUSED -> s.pausedSince = if (snap.positionUpdatedAt in 1..now) snap.positionUpdatedAt else now
                PlayState.STOPPED, PlayState.NONE -> s.endedSince = now
                PlayState.PLAYING, PlayState.BUFFERING -> if (prev != PlayState.PLAYING && prev != PlayState.BUFFERING) s.activeSince = now
            }
        }
        s.state = snap.state
        s.posMs = snap.positionMs
        s.posAt = snap.positionUpdatedAt
        s.speed = if (snap.speed.isFinite()) snap.speed else 1f
        s.remote = snap.remote
    }

    private fun expired(s: Sess, now: Long): Boolean {
        s.goneAt?.let { if (now - it >= cfg.goneGraceMs) return true }
        s.endedSince?.let { if (now - it >= cfg.endedGraceMs) return true }
        s.pausedSince?.let { if (now - it >= cfg.pauseExpiryMs) return true }
        return false
    }

    private fun rank(s: Sess): Int = when {
        s.goneAt != null || s.state == PlayState.STOPPED || s.state == PlayState.NONE -> 0
        s.state == PlayState.PAUSED -> 1
        else -> 2
    }

    private fun publish(now: Long) {
        sessions.values.removeAll { val g = it.goneAt; g != null && now - g > cfg.goneGraceMs + 60_000L }
        // art grace over: the picture we held back was real after all
        for (s in sessions.values) {
            val ch = s.trackChangedAt
            if (s.art == null && s.latestArt != null && ch != null && now - ch >= cfg.artGraceMs) s.art = s.latestArt
        }
        val cands = sessions.values.filter { it.key != null && !expired(it, now) }
        val best = cands.maxOfOrNull { rank(it) }
        val tied = cands.filter { rank(it) == best }
        val pick = tied.firstOrNull { it.id == selectedId }
            ?: tied.maxByOrNull { if (best == 2) it.activeSince else if (best == 1) (it.pausedSince ?: 0L) else it.lastEventAt }
        if (pick == null) {
            selectedId = null
            _state.value = null
            return
        }
        if (_state.value == null) epoch++
        selectedId = pick.id
        _state.value = toData(pick, now)
    }

    private fun toData(s: Sess, now: Long): NowPlayingData {
        val gone = s.goneAt != null
        val playing = s.state == PlayState.PLAYING && !gone
        val ch = s.trackChangedAt
        val stale = ch != null && s.posAt > 0 && s.posAt < ch - cfg.staleToleranceMs
        var syncable = !s.remote && s.posMs >= 0 && s.posAt > 0
        if (stale && now - ch!! > cfg.staleGiveUpMs) syncable = false
        val track = Track(s.key!!, s.title, s.artist, s.album, s.durationMs, s.mediaId, s.pkg, s.art)
        val clk = PositionClock(s.posMs.coerceAtLeast(0), s.posAt, s.speed, playing, s.durationMs, syncable, fresh = !stale)
        return NowPlayingData(s.id, track, if (playing || (s.state == PlayState.BUFFERING && !gone)) Status.PLAYING else Status.PAUSED, clk, epoch)
    }
}
