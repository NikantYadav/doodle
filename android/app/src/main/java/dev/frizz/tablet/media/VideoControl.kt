package dev.frizz.tablet.media

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

enum class MediaAction { PLAY, PAUSE, STOP, FORWARD, BACK, FULLSCREEN }

/** A parsed media_control call; [seconds] is only meaningful for FORWARD / BACK. */
data class MediaCommand(val action: MediaAction, val seconds: Int = 10) {
    companion object {
        const val DEFAULT_SEEK = 10
        const val MAX_SEEK = 3600

        fun parse(args: JsonObject): MediaCommand? {
            val a = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() ?: return null
            val action = when (a) {
                "play", "resume" -> MediaAction.PLAY
                "pause" -> MediaAction.PAUSE
                "stop" -> MediaAction.STOP
                "forward", "skip", "ahead" -> MediaAction.FORWARD
                "back", "rewind" -> MediaAction.BACK
                "fullscreen", "full_screen" -> MediaAction.FULLSCREEN
                else -> return null
            }
            val s = (args["seconds"] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
                ?.toInt()?.coerceIn(1, MAX_SEEK) ?: DEFAULT_SEEK
            return MediaCommand(action, s)
        }
    }
}

/**
 * "Never listen to the video": once a video makes sound during a conversation, its speech would reach Gemini as if the user said
 * it (and keep the conversation open for ever). [latched] = stop sending the mic and end the conversation; "Hey Jarvis" then
 * pauses the video and starts a new one. Latched until the next conversation, so a short buffering gap never reopens the mic.
 */
class VideoMicPolicy {
    @Volatile var latched = false
        private set
    private var conversing = false
    private var playing = false

    @Synchronized fun onConversationStart() { conversing = true; latched = false }
    @Synchronized fun onConversationEnd() { conversing = false }

    /** A video was opened by a tool: it starts by itself in a moment. */
    @Synchronized fun onVideoOpened() { playing = false; if (conversing) latched = true }

    /** Voice commands after which the video plays on. Pause and stop leave it silent, so the conversation may go on. */
    @Synchronized fun onCommand(a: MediaAction) {
        if (conversing && a != MediaAction.PAUSE && a != MediaAction.STOP) latched = true
    }

    /** Player state. Only a CHANGE to playing counts: at the wake event the video is still playing until our pause arrives. */
    @Synchronized fun onPlayerState(nowPlaying: Boolean) {
        if (nowPlaying && !playing && conversing) latched = true
        playing = nowPlaying
    }
}

/**
 * "Pause the video during a conversation and resume after it unless it was told to stop."
 * Only an explicit pause or stop given by voice during the conversation (or closing the video) cancels the resume.
 */
class VideoResumePolicy {
    private var wasPlaying = false
    private var told = false

    fun onConversationStart(playing: Boolean): Boolean { wasPlaying = playing; told = false; return playing }

    fun onCommand(a: MediaAction) {
        when (a) {
            MediaAction.PAUSE, MediaAction.STOP -> told = true
            MediaAction.PLAY -> { told = false; wasPlaying = true }
            else -> {}
        }
    }

    /** True if the video should be resumed now that the conversation is over. */
    fun onConversationEnd(videoStillOpen: Boolean): Boolean = (wasPlaying && !told && videoStillOpen).also { wasPlaying = false; told = false }
}
