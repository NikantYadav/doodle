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
