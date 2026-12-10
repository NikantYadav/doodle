package dev.frizz.tablet.tools

import dev.frizz.tablet.audio.MusicTools
import dev.frizz.tablet.net.ToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Android closes Spotify after some hours, and then the hub finds no player. For a request that should make music:
 * start Spotify and ask the hub again until the player shows up. Pure logic, [start] does the Android part.
 */
class PlayerWake(
    /** Starts Spotify. False = not possible, so the hub's error stands. */
    private val start: suspend () -> Boolean,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val mutex = Mutex()
    @Volatile private var starts = 0

    suspend fun call(tool: String, action: String?, request: suspend () -> ToolResult): ToolResult {
        val seen = starts
        val first = request()
        if (first.code != NO_PLAYER || !MusicTools.startsMusic(tool, action)) return first
        return mutex.withLock {
            // Two music calls of one sentence run side by side: only the first one starts Spotify.
            if (starts == seen) {
                if (!start()) return@withLock first
                starts++
            } else {
                val now = request()
                if (now.code != NO_PLAYER) return@withLock now
            }
            var last = first
            for (ms in WAITS_MS) {
                pause(ms)
                last = request()
                if (last.code != NO_PLAYER) break
            }
            last
        }
    }

    companion object {
        const val NO_PLAYER = "spotify_no_device"
        /** A cold Spotify needs some seconds to sign in as a player. */
        val WAITS_MS = longArrayOf(2_000, 3_000, 5_000)
    }
}
