package dev.frizz.tablet.nowplaying

/** Playback state of a media session, reduced to what the screen needs. */
enum class PlayState { PLAYING, PAUSED, BUFFERING, STOPPED, NONE }

/**
 * Artwork of one track. [id] is the identity of the picture (URI or a content hash), [handle] the platform image (a Bitmap on
 * the device, anything in tests) and [tint] the dominant colour computed from that same picture, so the three flip together.
 */
data class Artwork(val id: String, val handle: Any? = null, val tint: Int? = null)

/** Everything one media session says right now. Built by the platform adapter on every callback; the tracker is pure. */
data class SessionSnapshot(
    val sessionId: String,
    val pkg: String,
    val mediaId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long = 0,
    val art: Artwork? = null,
    val state: PlayState = PlayState.NONE,
    /** PlaybackState position at [positionUpdatedAt]; negative = unknown. */
    val positionMs: Long = -1,
    /** SystemClock.elapsedRealtime() base (PlaybackState.lastPositionUpdateTime); 0 = unknown. */
    val positionUpdatedAt: Long = 0,
    val speed: Float = 1f,
    /** Remote (cast / connect) playback: the local position is not the real one. */
    val remote: Boolean = false,
)

data class Track(
    val key: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val mediaId: String?,
    val pkg: String,
    /** Artwork that really belongs to THIS track (never the previous track's picture); null while it is missing or not yet confirmed. */
    val art: Artwork?,
) {
    val music: Boolean get() = TrackKind.isMusic(pkg, mediaId, title, artist, album, durationMs)
}

/** Position clock of the playing track. All times are SystemClock.elapsedRealtime() values. */
data class PositionClock(
    val positionMs: Long,
    val updatedAt: Long,
    val speed: Float,
    val playing: Boolean,
    val durationMs: Long,
    /** False for remote playback or an unknown position: synced lyrics must not be used. */
    val syncable: Boolean,
    /** False right after a track change until the player has sent a position of the NEW track. */
    val fresh: Boolean,
) {
    /** Position at [now], or null when it must not be trusted (not syncable or not fresh yet). */
    fun positionAt(now: Long): Long? {
        if (!syncable || !fresh) return null
        var p = positionMs
        // some players report speed 0 while playing: that must not freeze the lyrics
        if (playing && updatedAt > 0) p += ((now - updatedAt).coerceAtLeast(0) * (if (speed > 0f) speed else 1f)).toLong()
        if (durationMs > 0) {
            if (p > durationMs + 3_000) return null     // belongs to a longer, previous track
            p = p.coerceAtMost(durationMs)
        }
        return p.coerceAtLeast(0)
    }
}

enum class Status { PLAYING, PAUSED }

/** What the tracker publishes: the one track to show, its playback clock and a counter that tells listening sessions apart. */
data class NowPlayingData(
    val sessionId: String,
    val track: Track,
    val status: Status,
    val clock: PositionClock,
    /** Increments when music starts after nothing was showing (not on pauses, skips or app switches). */
    val epoch: Int,
)

/** Music vs ads, podcasts and video. Only music gets a lyrics lookup. */
object TrackKind {
    private val NON_MUSIC_PACKAGES = setOf(
        "com.google.android.youtube", "com.android.chrome", "org.mozilla.firefox", "com.netflix.mediaclient",
        "com.amazon.avod.thirdpartyclient", "in.startv.hotstar", "com.google.android.apps.podcasts", "com.audible.application",
        "com.spotify.podcasts", "com.samsung.android.video",
    )
    private val NON_MUSIC_ID = Regex("(?i)(:episode:|:show:|:ad:|:ads:|\\bads?/|advert|podcast)")
    const val MIN_MUSIC_MS = 45_000L
    private const val MAX_UNALBUMED_MS = 25 * 60_000L

    fun isMusic(pkg: String, mediaId: String?, title: String, artist: String, album: String, durationMs: Long): Boolean {
        if (pkg in NON_MUSIC_PACKAGES) return false
        if (mediaId != null && NON_MUSIC_ID.containsMatchIn(mediaId)) return false
        if (title.isBlank() || artist.isBlank()) return false
        val t = title.trim().lowercase()
        if (t == "advertisement" || t == "spotify" || t == "ad") return false
        if (durationMs in 1 until MIN_MUSIC_MS) return false
        if (album.isBlank() && durationMs > MAX_UNALBUMED_MS) return false
        return true
    }
}
