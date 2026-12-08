package dev.frizz.tablet.service

import dev.frizz.tablet.audio.MusicTools

/**
 * "A song or video was asked for and plays now: stop listening, do not talk over it" (see AssistantController).
 * `show_panel` and `set_home` are decoration, never "something else was asked": a batch or message made only of them leaves the
 * state untouched, and next to a media call they are ignored.
 */
object MediaRule {
    val NEUTRAL_TOOLS = setOf("show_panel", "set_home")

    data class Call(val name: String, val action: String?)

    /** [onlyMedia]: every real request of the last tool message starts media. [quiet]: reply is shown, not spoken. */
    data class Turn(val onlyMedia: Boolean = false, val quiet: Boolean = false)

    fun startsMedia(name: String, action: String?) =
        name == "youtube_play" || name == "media_control" || MusicTools.startsMusic(name, action)

    /** A tool-call message arrived. */
    fun onToolCalls(t: Turn, calls: List<Call>): Turn {
        val real = calls.filter { it.name !in NEUTRAL_TOOLS }
        if (real.isEmpty()) return t
        return Turn(onlyMedia = real.all { startsMedia(it.name, it.action) }, quiet = false)
    }

    /** Tool results came back. */
    fun onToolsDone(t: Turn, roomTaken: Boolean, toolsInFlight: Int): Turn =
        t.copy(quiet = roomTaken && t.onlyMedia && toolsInFlight == 0)
}
