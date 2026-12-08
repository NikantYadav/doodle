package dev.frizz.tablet.service

import dev.frizz.tablet.net.Mood
import dev.frizz.tablet.net.Panel

/**
 * Answer elements on the normal screen (CONTRACT.md "Adaptive screen"). Everything the lifetime rules need lives IN the value
 * ([convEndedAt], [touchedAt], the panel's own checklist/steps flag), so expiry is a pure function of (answer, now).
 *
 * [panel] == null means "mood only": nothing is drawn, the screen is just tinted.
 */
data class Answer(
    val panel: Panel?,
    val mood: Mood,
    val shownAt: Long,
    /** When the conversation that produced it ended; null while a conversation is running (it can not expire then). */
    val convEndedAt: Long?,
    /** Last time somebody touched the elements. */
    val touchedAt: Long = 0L,
    /** Shown as a sheet over an open video/article/web page/panel view until closed or the conversation ends. */
    val sheetOpen: Boolean = false,
    /** Set when a panel with the same id replaced the content in place (the elements flash once). */
    val updatedAt: Long = 0L,
)

enum class CloseStep { SHEET, SCREEN, ANSWER, NONE }

object AnswerLogic {
    const val TTL_MS = 5 * 60_000L
    const val STICKY_TTL_MS = 45 * 60_000L
    const val MOOD_ONLY_TTL_MS = 2 * 60_000L

    fun ttl(a: Answer): Long = when {
        a.panel == null -> MOOD_ONLY_TTL_MS
        a.panel.sticky -> STICKY_TTL_MS
        else -> TTL_MS
    }

    /** Gone: [ttl] after the conversation ended or after the last touch, whichever is later. Never while a conversation runs. */
    fun expired(a: Answer, now: Long): Boolean {
        val ended = a.convEndedAt ?: return false
        return now - maxOf(ended, a.touchedAt) > ttl(a)
    }

    /** A panel arrived. Same id as the one on screen = update in place (same entrance state, no new sheet decision). */
    fun show(cur: Answer?, panel: Panel, now: Long, conversing: Boolean, screenOpen: Boolean): Answer {
        val old = cur?.panel
        if (cur != null && old != null && old.id == panel.id)
            return cur.copy(panel = panel, mood = panel.mood, updatedAt = now, sheetOpen = cur.sheetOpen || screenOpen, convEndedAt = if (conversing) null else cur.convEndedAt)
        return Answer(panel, panel.mood, shownAt = now, convEndedAt = if (conversing) null else now, sheetOpen = screenOpen)
    }

    /** A `mood` card. With elements on screen it only recolours them; a neutral mood on its own clears the tint. */
    fun mood(cur: Answer?, mood: Mood, now: Long, conversing: Boolean): Answer? {
        if (cur?.panel != null) return cur.copy(mood = mood)
        if (mood == Mood.NEUTRAL) return null
        return Answer(null, mood, shownAt = now, convEndedAt = if (conversing) null else now)
    }

    fun conversationStarted(a: Answer?): Answer? = a?.copy(convEndedAt = null)

    /** The sheet ends with the conversation; the elements stay for the home screen. */
    fun conversationEnded(a: Answer?, now: Long): Answer? = a?.copy(convEndedAt = a.convEndedAt ?: now, sheetOpen = false)

    fun touch(a: Answer?, now: Long): Answer? = a?.copy(touchedAt = now)

    fun sheetVisible(a: Answer?, screenOpen: Boolean): Boolean = a?.panel != null && screenOpen && a.sheetOpen

    /** close_screen / Back: the sheet first, then the open screen, then the answer itself. */
    fun closeStep(a: Answer?, screenOpen: Boolean): CloseStep = when {
        sheetVisible(a, screenOpen) -> CloseStep.SHEET
        screenOpen -> CloseStep.SCREEN
        a != null -> CloseStep.ANSWER
        else -> CloseStep.NONE
    }

    /** Mood of the screen: error colours always win. */
    fun effectiveMood(a: Answer?, phase: Phase): Mood = if (phase == Phase.ERROR) Mood.NEUTRAL else a?.mood ?: Mood.NEUTRAL
}
