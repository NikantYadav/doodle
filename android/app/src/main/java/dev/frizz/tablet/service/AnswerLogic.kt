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
    /** The exchange (one request and its reply, see [TurnTracker]) that last showed or kept the panel. */
    val turn: Int = 0,
    /** The exchange that last set [mood] with a card of its own. */
    val moodTurn: Int = 0,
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
    fun show(cur: Answer?, panel: Panel, now: Long, conversing: Boolean, screenOpen: Boolean, turn: Int = 0): Answer {
        val old = cur?.panel
        if (cur != null && old != null && old.id == panel.id)
            return cur.copy(panel = panel, mood = panel.mood, turn = turn, moodTurn = turn, updatedAt = now, sheetOpen = cur.sheetOpen || screenOpen, convEndedAt = if (conversing) null else cur.convEndedAt)
        return Answer(panel, panel.mood, shownAt = now, convEndedAt = if (conversing) null else now, sheetOpen = screenOpen, turn = turn, moodTurn = turn)
    }

    /** A `mood` card. With elements on screen it only recolours them; a neutral mood on its own clears the tint. */
    fun mood(cur: Answer?, mood: Mood, now: Long, conversing: Boolean, turn: Int = 0): Answer? {
        if (cur?.panel != null) return cur.copy(mood = mood, moodTurn = turn)
        if (mood == Mood.NEUTRAL) return null
        return Answer(null, mood, shownAt = now, convEndedAt = if (conversing) null else now, turn = turn, moodTurn = turn)
    }

    /** show_panel(keep): a follow-up about what is shown, so it now belongs to this exchange. */
    fun keep(cur: Answer?, mood: Mood?, turn: Int): Answer? =
        cur?.copy(turn = turn, moodTurn = turn, mood = mood ?: cur.mood)

    /**
     * Exchange [turn] has been answered. Whatever an earlier one put up and this one neither replaced nor kept goes away.
     * A mood set by this exchange survives on its own (small talk after a panel).
     */
    fun settle(cur: Answer?, turn: Int): Answer? = when {
        cur == null || cur.turn >= turn -> cur
        cur.moodTurn >= turn && cur.mood != Mood.NEUTRAL -> cur.copy(panel = null, turn = turn, sheetOpen = false)
        else -> null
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

/**
 * Splits the Live message stream into exchanges and says when the screen of the previous one is stale.
 * An exchange opens at the first sign of activity and closes at turnComplete or an interruption. Late input transcription of
 * the running exchange does not open a new one. Pure; the controller feeds it.
 */
class TurnTracker {
    var turn = 0
        private set
    private var open = false
    /** The user asked something that has not been settled yet (a continuation without new input never clears the screen). */
    private var asked = false
    private var answered = false
    private val tools = mutableListOf<String>()

    private fun touch() {
        if (open) return
        open = true; answered = false; tools.clear(); turn++
    }

    fun input() { touch(); asked = true }
    fun output() { touch(); answered = true }
    fun tool(names: List<String>) { touch(); tools += names }
    /** A turnComplete while a tool is still running is not the end of the exchange. */
    fun turnComplete(toolsInFlight: Int) { if (toolsInFlight == 0) { if (tools.isNotEmpty()) answered = true; open = false } }
    /** Talked over: the question stays pending and is settled by the reply that does finish. */
    fun interrupted() { open = false; answered = false }
    /** A new session: nothing of the last one is still pending. */
    fun reset() { open = false; asked = false; answered = false; tools.clear() }

    /**
     * True exactly once per answered request, unless it only adjusted the device (the elements are still wanted then).
     * Only after the exchange has closed: the model may speak first and call show_panel(keep) or set_timer afterwards.
     */
    fun shouldSettle(toolsInFlight: Int): Boolean {
        if (open || !asked || !answered || toolsInFlight > 0) return false
        asked = false
        return tools.isEmpty() || !tools.all { it in KEEPS_SCREEN }
    }

    companion object {
        val KEEPS_SCREEN = setOf(
            "set_timer", "cancel_timer", "set_volume", "set_brightness", "set_home", "get_device_status", "stop_listening",
            "close_screen", "manage_panels",
        )
    }
}
