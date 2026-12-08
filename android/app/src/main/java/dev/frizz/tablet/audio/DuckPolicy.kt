package dev.frizz.tablet.audio

import dev.frizz.tablet.service.Phase
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Setting "When I'm talking to Frizz". */
enum class DuckMode(val key: String, val label: String) {
    LOWER("lower", "Lower music"), PAUSE("pause", "Pause music"), NONE("none", "Do nothing");

    companion object { fun of(key: String?) = values().firstOrNull { it.key == key } ?: LOWER }
}

enum class FocusKind { NONE, MAY_DUCK, TRANSIENT }

/** What the user did to the music with a tool during the conversation (the last one wins). */
enum class MusicIntent { NONE, PAUSED, PLAYING }

object MusicTools {
    /** Hub Spotify tools. Anything else (including device media_control, which is the on-screen video only) is not a music command. */
    fun intentOf(tool: String): MusicIntent = when (tool) {
        "pause" -> MusicIntent.PAUSED
        "play", "resume", "next", "previous", "play_my_playlist", "recommend" -> MusicIntent.PLAYING
        else -> MusicIntent.NONE
    }

    /** Calls after which a song is audible. Then Frizz goes quiet, gives the volume back and stops listening, so no start is missed. */
    fun startsMusic(tool: String, action: String?): Boolean = when (tool) {
        "play", "resume", "next", "previous", "play_my_playlist" -> true
        "queue_songs" -> action == "play_now"
        "recommend" -> action == "play"
        else -> false
    }
}

/** Volume level saved while we hold the music stream down, so a crash or kill can be repaired at the next start. */
data class DuckRecord(val original: Int, val applied: Int)

/**
 * Pure decision logic of "lower the music while Frizz listens". No Android types, fully unit tested.
 *
 * Rules:
 *  - Focus: LOWER asks for transient may-duck, PAUSE for transient (others pause), NONE for nothing.
 *  - Volume cap only in LOWER, only if other media was really playing when the conversation began, and never on a fixed-volume
 *    output. While LISTENING (and THINKING, which holds) the stream is capped; while SPEAKING it is restored (Frizz's own voice
 *    is on the music stream; focus keeps the music itself ducked).
 *  - Any volume that is not one we set (hardware keys, set_volume, set_spotify_volume) wins: from then on we never touch the
 *    stream again in this conversation, and nothing is "restored" over it.
 *  - If the user paused the music during the conversation, releasing focus must not restart it: the caller holds a permanent
 *    focus for a short while instead of just abandoning ([holdFocusAfterEnd]).
 */
class DuckPolicy(
    val mode: DuckMode,
    private val maxVolume: Int,
    private val fixedVolume: Boolean = false,
    private val lowFraction: Float = 0.2f,
    /** Bluetooth absolute volume maps 15 steps onto 127; read-backs can differ by one step. */
    private val tolerance: Int = 1,
) {
    var original: Int? = null; private set
    /** Last stream value we wrote (null = never). */
    var applied: Int? = null; private set
    var active = false; private set
    var yielded = false; private set
    var intent = MusicIntent.NONE; private set
    /** The value the user chose, when [yielded]. */
    var userVolume: Int? = null; private set

    fun focusKind() = when (mode) { DuckMode.LOWER -> FocusKind.MAY_DUCK; DuckMode.PAUSE -> FocusKind.TRANSIENT; DuckMode.NONE -> FocusKind.NONE }

    fun cap(): Int = max(1, (maxVolume * lowFraction).roundToInt())

    /** Conversation begins. Returns the level to ramp down to (after the chime) or null for "leave the volume alone". */
    fun begin(current: Int, otherMediaPlaying: Boolean): Int? {
        active = true; yielded = false; intent = MusicIntent.NONE; userVolume = null; applied = null; original = null
        if (mode != DuckMode.LOWER || fixedVolume || maxVolume <= 1 || !otherMediaPlaying) return null
        val low = cap()
        if (current <= low) return null
        original = current
        return low
    }

    /** True while we are responsible for the stream volume. */
    val managing: Boolean get() = active && original != null && !yielded

    /** The level to reach for [phase], or null to keep whatever is set (also what makes THINKING and brief flickers not pump). */
    fun targetFor(phase: Phase): Int? {
        if (!managing) return null
        return when (phase) {
            Phase.LISTENING -> cap()
            Phase.SPEAKING -> original
            else -> null
        }
    }

    /** How long a phase must be stable before the ramp starts: restore quickly for speech, lower reluctantly. */
    fun settleMs(phase: Phase): Long = if (phase == Phase.SPEAKING) 120L else 500L

    private val recent = ArrayDeque<Pair<Int, Long>>()

    /** We set the stream to [level] at [nowMs]. Broadcasts of our own ramp steps can arrive late, so every recent write counts as ours. */
    fun wrote(level: Int, nowMs: Long = 0L) {
        applied = level
        recent.addLast(level to nowMs)
        while (recent.size > 16) recent.removeFirst()
    }

    /** The stream volume was observed to be [v]. Returns true if this is an outside change we now yield to. */
    fun observed(v: Int, nowMs: Long = 0L): Boolean {
        if (!managing) return false
        val a = applied
        if (a != null && abs(v - a) <= tolerance) return false
        if (recent.any { (lvl, at) -> nowMs - at <= OWN_ECHO_MS && abs(v - lvl) <= tolerance }) return false
        if (a == null && original != null && abs(v - original!!) <= tolerance) return false   // before our first write
        yielded = true; userVolume = v
        return true
    }

    /** A tool is about to set the volume itself (set_volume): its value wins even before the broadcast arrives. */
    fun toolSetsVolume(v: Int) { if (managing) { yielded = true; userVolume = v } }

    fun noteTool(name: String) {
        val i = MusicTools.intentOf(name)
        if (i != MusicIntent.NONE) intent = i
    }

    /** Conversation over (any reason). Returns the level to restore to, or null (nothing to restore / the user's value stands). */
    fun end(current: Int): Int? {
        val o = original
        val restore = if (active && o != null && !yielded) {
            val a = applied
            // someone changed the volume after our last write and we have not seen it yet: theirs wins
            if (a != null && abs(current - a) > tolerance) null
            else if (current == o) null else o
        } else null
        active = false
        return restore
    }

    /** After the conversation: hold a permanent focus briefly so the app that was paused by the user does not auto-resume. */
    fun holdFocusAfterEnd(): Boolean = intent == MusicIntent.PAUSED && mode != DuckMode.NONE

    companion object {
        const val OWN_ECHO_MS = 1500L

        /** Start-up repair after a crash or kill while the volume was lowered. Returns the level to set, or null. */
        fun repair(record: DuckRecord?, current: Int, tolerance: Int = 1): Int? {
            record ?: return null
            if (record.original == record.applied) return null
            // `applied` is the lowest level we go to; anything between it and the original is our own ramp, cut short.
            return if (current >= record.applied - tolerance && current < record.original) record.original else null
        }
    }
}
