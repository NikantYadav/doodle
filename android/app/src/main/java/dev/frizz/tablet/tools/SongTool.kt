package dev.frizz.tablet.tools

import dev.frizz.tablet.net.ToolResult
import dev.frizz.tablet.nowplaying.NowPlayingData
import dev.frizz.tablet.nowplaying.Status
import dev.frizz.tablet.nowplaying.Track
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs

/**
 * Device tool identify_song ("what song is this"). A song playing on the tablet itself is simply read from its media
 * session; anything else is recorded and named by the hub. Pure logic: the Android parts are passed in.
 */
class SongTool(
    private val enabled: () -> Boolean,
    private val seconds: () -> Int,
    private val ownSong: () -> Track?,
    /** Raw PCM16 mono 16 kHz of the room, null if the mic could not be used. */
    private val record: suspend (ms: Int) -> ByteArray?,
    private val lookUp: suspend (ByteArray) -> ToolResult,
) {
    private val mutex = Mutex()

    suspend fun execute(): ToolOutcome {
        if (!enabled()) return ToolOutcome(errorJson("Song recognition is off in Settings > Music"))
        ownSong()?.let { t ->
            return ToolOutcome(buildJsonObject {
                put("ok", true); put("found", true); put("playing_on", "tablet")
                put("title", t.title); put("artist", t.artist); put("album", t.album)
            })
        }
        return mutex.withLock {
            val pcm = record(clampSeconds(seconds()) * 1000)
            if (pcm == null || isSilent(pcm)) return@withLock ToolOutcome(errorJson("The microphone is not picking anything up"))
            val r = lookUp(pcm)
            val result = r.result
            if (r.error != null || result == null) ToolOutcome(errorJson(r.error ?: "No answer from the hub"))
            else ToolOutcome(JsonObject(result + buildJsonObject { put("ok", true) }), r.ui)
        }
    }

    companion object {
        const val NAME = "identify_song"
        /** Shazam looks at 12 s at most, and under 5 s it often misses. */
        val SECONDS = listOf(5, 8, 12)
        const val DEFAULT_SECONDS = 8

        fun clampSeconds(s: Int) = s.coerceIn(SECONDS.first(), SECONDS.last())

        /**
         * The tablet's own song, if it is what can be heard: playing now, or playing when the conversation began
         * ([playingAtStart], its key; Frizz may have paused it to listen to you). An old paused song does not count.
         */
        fun ownSong(now: NowPlayingData?, playingAtStart: String?): Track? =
            now?.takeIf { it.track.music && (it.status == Status.PLAYING || it.track.key == playingAtStart) }?.track

        /** All samples next to zero: a muted or blocked mic, not a quiet room. */
        fun isSilent(pcm: ByteArray): Boolean {
            var i = 0
            while (i + 1 < pcm.size) {
                if (abs(((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()) > 16) return false
                i += 2
            }
            return true
        }
    }
}
