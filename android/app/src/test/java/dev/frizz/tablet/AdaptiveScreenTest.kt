package dev.frizz.tablet

import dev.frizz.tablet.net.FrizzJson
import dev.frizz.tablet.net.HubParsing
import dev.frizz.tablet.net.Mood
import dev.frizz.tablet.net.Panel
import dev.frizz.tablet.net.PanelIcon
import dev.frizz.tablet.net.PanelParsing
import dev.frizz.tablet.net.SectionKind
import dev.frizz.tablet.net.SectionWidth
import dev.frizz.tablet.service.Answer
import dev.frizz.tablet.service.AnswerLogic
import dev.frizz.tablet.service.CloseStep
import dev.frizz.tablet.service.Phase
import dev.frizz.tablet.service.TurnTracker
import dev.frizz.tablet.ui.screens.PanelLayout
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveScreenTest {
    private fun panel(json: String): Panel = PanelParsing.parse(FrizzJson.parseToJsonElement(json))!!
    private val plain = panel("""{"id":"a","title":"A","sections":[{"kind":"text","text":"x"}]}""")
    private val sticky = panel("""{"id":"s","title":"S","sections":[{"kind":"checklist","items":[{"title":"x"}]}]}""")
    private val min = 60_000L

    // ---- parsing ----
    @Test fun newKindsWidthIconAndMood() {
        val p = panel("""{"title":"Weather","mood":"Sunny","sections":[
          {"kind":"hero","width":"full","items":[{"title":"Cloudy","value":"21°","detail":"High 24","icon":"sun"}]},
          {"kind":"tiles","width":"HALF","items":[{"title":"Tue","value":"23°","icon":"rain"},{"title":"Wed","icon":"tornado"}]},
          {"kind":"compare","columns":["Battery","Weight"],"items":[{"title":"A","value":"€1","cells":["14 h","1 kg"]},{"title":"B","cells":["9 h"]}]},
          {"kind":"text","width":"wide","text":"x"}]}""")
        assertEquals(Mood.SUNNY, p.mood)
        assertEquals(listOf(SectionKind.HERO, SectionKind.TILES, SectionKind.COMPARE, SectionKind.TEXT), p.sections.map { it.kind })
        assertEquals(SectionWidth.FULL, p.sections[0].width); assertEquals(SectionWidth.HALF, p.sections[1].width)
        assertNull(p.sections[3].width)                                       // unknown width = the tablet decides
        assertEquals(PanelIcon.SUN, p.sections[0].items[0].icon); assertEquals(PanelIcon.RAIN, p.sections[1].items[0].icon)
        assertNull(p.sections[1].items[1].icon)                               // anything else is dropped
        assertEquals(listOf("14 h", "1 kg"), p.sections[2].items[0].cells); assertEquals(listOf("Battery", "Weight"), p.sections[2].columns)
    }

    @Test fun everyIconAndMoodNameParses() {
        for (n in listOf("sun", "cloud", "rain", "snow", "storm", "fog", "wind", "moon")) assertNotNull(n, PanelParsing.iconOf(n))
        for (n in listOf("warm", "cool", "fresh", "sunny", "calm", "alert")) assertTrue(n, PanelParsing.moodOf(n) != Mood.NEUTRAL)
        assertEquals(Mood.NEUTRAL, PanelParsing.moodOf("pink")); assertEquals(Mood.NEUTRAL, PanelParsing.moodOf(null)); assertEquals(Mood.NEUTRAL, PanelParsing.moodOf("purple"))
    }

    @Test fun oldPanelsStillParse() {
        val p = panel("""{"id":"x","title":"Old","accent":"teal","sections":[{"kind":"stats","items":[{"title":"a","value":"1"}]},{"kind":"mystery","items":["a"]}]}""")
        assertEquals(Mood.NEUTRAL, p.mood); assertEquals(SectionKind.LIST, p.sections[1].kind); assertNull(p.sections[0].width)
    }

    @Test fun moodCardAndRemovedDisplayCard() {
        val m = HubParsing.parseUiCard(FrizzJson.parseToJsonElement("""{"type":"mood","mood":"warm"}"""))!!
        assertEquals("mood", m.type); assertEquals(Mood.WARM, m.mood)
        assertEquals(Mood.NEUTRAL, HubParsing.parseUiCard(FrizzJson.parseToJsonElement("""{"type":"mood","mood":"nonsense"}"""))!!.mood)
        val d = HubParsing.parseUiCard(FrizzJson.parseToJsonElement("""{"type":"display","title":"Old","html":"<p>x</p>"}"""))!!
        assertEquals("text", d.type); assertEquals("Old", d.title)
        val pc = HubParsing.parseUiCard(FrizzJson.parseToJsonElement("""{"type":"panel","panel":{"title":"P","mood":"calm","sections":[{"kind":"hero","items":[{"value":"1"}]}]}}"""))!!
        assertEquals("panel", pc.type); assertEquals(Mood.CALM, pc.panel!!.mood)
    }

    // ---- layout ----
    @Test fun twoHalvesShareARowOnlyWhenThereIsRoom() {
        val p = panel("""{"title":"T","sections":[
          {"kind":"text","text":"a"},{"kind":"progress","width":"half","items":[{"title":"x","number":1}]},{"kind":"list","width":"half","items":[{"title":"y"}]},
          {"kind":"bars","width":"half","items":[{"title":"z","number":1}]},{"kind":"table","items":[{"cells":["a"]}]}]}""")
        assertEquals(listOf(1, 2, 1, 1), PanelLayout.rows(p.sections, true).map { it.size })           // a lone half is a full row
        assertEquals(listOf(1, 1, 1, 1, 1), PanelLayout.rows(p.sections, false).map { it.size })
        assertEquals(p.sections.map { it.srcIndex }, PanelLayout.rows(p.sections, true).flatten().map { it.srcIndex })   // reading order kept
    }

    @Test fun tabletDecidesWidthWhenMissing() {
        val p = panel("""{"title":"T","sections":[{"kind":"hero","items":[{"value":"1"}]},{"kind":"tiles","items":[{"title":"a"}]},{"kind":"compare","items":[{"title":"a"},{"title":"b"}]},
          {"kind":"progress","items":[{"title":"a","number":1}]},{"kind":"checklist","items":[{"title":"a"}]}]}""")
        assertEquals(listOf(SectionWidth.FULL, SectionWidth.FULL, SectionWidth.FULL, SectionWidth.HALF, SectionWidth.HALF), p.sections.map { PanelLayout.widthOf(it) })
        assertEquals(listOf(1, 1, 1, 2), PanelLayout.rows(p.sections, true).map { it.size })
    }

    // ---- lifetime ----
    private fun shown(p: Panel, conversing: Boolean = false, now: Long = 0) = AnswerLogic.show(null, p, now, conversing, screenOpen = false)

    @Test fun neverExpiresWhileTalkingThenFiveMinutes() {
        val a = shown(plain, conversing = true)
        assertFalse(AnswerLogic.expired(a, 999 * min))                     // conversation still running
        val ended = AnswerLogic.conversationEnded(a, 10 * min)!!
        assertFalse(AnswerLogic.expired(ended, 15 * min)); assertTrue(AnswerLogic.expired(ended, 15 * min + 1))
    }

    @Test fun touchRestartsTheTimeout() {
        val ended = AnswerLogic.conversationEnded(shown(plain, true), 0)!!
        val touched = AnswerLogic.touch(ended, 4 * min)!!
        assertFalse(AnswerLogic.expired(touched, 9 * min)); assertTrue(AnswerLogic.expired(touched, 9 * min + 1))
        assertTrue(AnswerLogic.expired(ended, 5 * min + 1))
    }

    @Test fun checklistsAndStepsStayFortyFiveMinutes() {
        assertTrue(sticky.sticky); assertFalse(plain.sticky)
        assertTrue(panel("""{"title":"S","sections":[{"kind":"steps","items":[{"title":"x"}]}]}""").sticky)
        val a = AnswerLogic.conversationEnded(shown(sticky, true), 0)!!
        assertFalse(AnswerLogic.expired(a, 45 * min)); assertTrue(AnswerLogic.expired(a, 45 * min + 1))
    }

    @Test fun moodOnlyLastsTwoMinutesAfterTheConversation() {
        val a = AnswerLogic.mood(null, Mood.WARM, 0, conversing = true)!!
        assertNull(a.panel); assertFalse(AnswerLogic.expired(a, 100 * min))
        val ended = AnswerLogic.conversationEnded(a, 0)!!
        assertFalse(AnswerLogic.expired(ended, 2 * min)); assertTrue(AnswerLogic.expired(ended, 2 * min + 1))
        assertNull(AnswerLogic.mood(null, Mood.NEUTRAL, 0, false))        // neutral on its own clears
    }

    @Test fun anAnswerArrivingAfterTheConversationStartsItsTimerAtOnce() {
        val a = shown(plain, conversing = false, now = 7 * min)
        assertTrue(AnswerLogic.expired(a, 12 * min + 1)); assertFalse(AnswerLogic.expired(a, 12 * min))
    }

    @Test fun newConversationPausesTheTimerAgain() {
        val ended = AnswerLogic.conversationEnded(shown(plain, true), 0)!!
        assertNull(AnswerLogic.conversationStarted(ended)!!.convEndedAt)
        assertFalse(AnswerLogic.expired(AnswerLogic.conversationStarted(ended)!!, 99 * min))
    }

    @Test fun samePanelIdUpdatesInPlace() {
        val a = shown(plain, true, now = 5)
        val b = AnswerLogic.show(a, plain.copy(title = "A2", mood = Mood.COOL), 100, true, false)
        assertEquals(5L, b.shownAt); assertEquals(100L, b.updatedAt); assertEquals("A2", b.panel!!.title); assertEquals(Mood.COOL, b.mood)
        val c = AnswerLogic.show(b, sticky, 200, true, false)             // another id replaces it
        assertEquals(200L, c.shownAt); assertEquals(0L, c.updatedAt); assertEquals("s", c.panel!!.id)
    }

    @Test fun moodCardOnTopOfElementsOnlyRecolours() {
        val a = shown(plain, true)
        val b = AnswerLogic.mood(a, Mood.ALERT, 5, true)!!
        assertEquals(plain, b.panel); assertEquals(Mood.ALERT, b.mood)
    }

    @Test fun errorColoursAlwaysWin() {
        val a = shown(plain.copy(mood = Mood.WARM), true)
        assertEquals(Mood.WARM, AnswerLogic.effectiveMood(a, Phase.SPEAKING)); assertEquals(Mood.WARM, AnswerLogic.effectiveMood(a, Phase.IDLE))
        assertEquals(Mood.NEUTRAL, AnswerLogic.effectiveMood(a, Phase.ERROR)); assertEquals(Mood.NEUTRAL, AnswerLogic.effectiveMood(null, Phase.IDLE))
    }

    // ---- sheet over screens and close order ----
    @Test fun answerOverAnOpenScreenIsASheetUntilTheConversationEnds() {
        val a = AnswerLogic.show(null, plain, 0, true, screenOpen = true)
        assertTrue(a.sheetOpen); assertTrue(AnswerLogic.sheetVisible(a, true)); assertFalse(AnswerLogic.sheetVisible(a, false))
        val after = AnswerLogic.conversationEnded(a, 10)!!
        assertFalse(AnswerLogic.sheetVisible(after, true)); assertNotNull(after.panel)       // gone from the video, still there for home
        assertFalse(AnswerLogic.sheetVisible(AnswerLogic.mood(null, Mood.WARM, 0, true), true))   // a mood never makes a sheet
    }

    @Test fun closeOrderSheetThenScreenThenAnswer() {
        var a: Answer? = AnswerLogic.show(null, plain, 0, true, screenOpen = true)
        assertEquals(CloseStep.SHEET, AnswerLogic.closeStep(a, true)); a = a!!.copy(sheetOpen = false)
        assertEquals(CloseStep.SCREEN, AnswerLogic.closeStep(a, true))
        assertEquals(CloseStep.ANSWER, AnswerLogic.closeStep(a, false))
        assertEquals(CloseStep.NONE, AnswerLogic.closeStep(null, false))
        assertEquals(CloseStep.SCREEN, AnswerLogic.closeStep(null, true))
    }

    // ---- stale elements ----
    private fun exchange(t: TurnTracker, vararg tools: String): Boolean {
        t.input()
        if (tools.isNotEmpty()) t.tool(tools.toList())
        t.output()
        t.turnComplete(0)
        return t.shouldSettle(0)
    }

    /** The model says a few words first and only then calls the tool. */
    private fun speaksFirst(t: TurnTracker, tool: String?): Boolean {
        t.input(); t.output()
        assertFalse(t.shouldSettle(0))
        if (tool != null) { t.tool(listOf(tool)); assertFalse(t.shouldSettle(1)); t.output() }
        t.turnComplete(0)
        return t.shouldSettle(0)
    }

    @Test fun nothingIsDecidedUntilTheReplyHasFinished() {
        val t = TurnTracker()
        assertFalse(speaksFirst(t, "set_timer"))
        assertTrue(speaksFirst(t, null))
        assertTrue(speaksFirst(t, "show_panel"))           // keep: settles, but the kept answer now belongs to this exchange
        val kept = AnswerLogic.keep(AnswerLogic.show(null, plain, 0, true, false, t.turn - 1), null, t.turn)
        assertEquals(kept, AnswerLogic.settle(kept, t.turn))
    }

    @Test fun anAnswerThatDoesNotRefreshTheScreenClearsIt() {
        val t = TurnTracker()
        exchange(t, "show_panel")
        val shown = AnswerLogic.show(null, sticky, 0, true, false, t.turn)
        assertEquals(shown, AnswerLogic.settle(shown, t.turn))                 // its own exchange never clears it
        assertTrue(exchange(t))
        assertNull(AnswerLogic.settle(shown, t.turn))
    }

    @Test fun replacedKeptAndMoodOnly() {
        val old = AnswerLogic.show(null, plain, 0, true, false, 1)
        assertNotNull(AnswerLogic.settle(AnswerLogic.show(old, plain, 1, true, false, 2), 2))
        assertNotNull(AnswerLogic.settle(AnswerLogic.keep(old, null, 2), 2)!!.panel)
        val m = AnswerLogic.settle(AnswerLogic.mood(old, Mood.WARM, 1, true, 2), 2)!!
        assertNull(m.panel); assertEquals(Mood.WARM, m.mood)
        assertNull(AnswerLogic.settle(m, 3))
        assertNull(AnswerLogic.keep(null, Mood.WARM, 2))
    }

    @Test fun deviceAdjustmentsKeepTheScreen() {
        val t = TurnTracker()
        assertFalse(exchange(t, "set_timer"))
        assertFalse(exchange(t, "stop_listening"))
        assertTrue(exchange(t, "set_timer", "get_weather"))
    }

    @Test fun waitsForToolsAndIgnoresContinuationsAndLateTranscription() {
        val t = TurnTracker()
        t.input(); t.tool(listOf("show_panel")); t.output()
        t.turnComplete(1); val asked = t.turn
        assertFalse(t.shouldSettle(1))
        t.output(); assertEquals(asked, t.turn)                                 // a turnComplete mid-tool did not split it
        t.input(); assertEquals(asked, t.turn)                                  // late transcription: same exchange
        t.turnComplete(0); assertTrue(t.shouldSettle(0)); assertFalse(t.shouldSettle(0))
        t.reset(); t.output(); t.turnComplete(0); assertFalse(t.shouldSettle(0))        // nothing was asked: nothing is cleared
    }

    @Test fun aTalkedOverQuestionIsSettledByTheReplyThatFinishes() {
        val t = TurnTracker()
        t.input(); assertFalse(t.shouldSettle(0))
        t.output(); t.input(); t.interrupted(); assertFalse(t.shouldSettle(0))
        t.turnComplete(0); assertFalse(t.shouldSettle(0))
        t.output(); t.turnComplete(0); assertTrue(t.shouldSettle(0))
    }
}
