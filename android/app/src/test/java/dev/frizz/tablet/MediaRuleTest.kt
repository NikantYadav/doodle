package dev.frizz.tablet

import dev.frizz.tablet.service.MediaRule
import dev.frizz.tablet.service.MediaRule.Call
import dev.frizz.tablet.service.MediaRule.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rule of commit 5dd0962 (songs and videos take the room) must not be weakened by show_panel / set_home. */
class MediaRuleTest {
    private val yt = Call("youtube_play", null)
    private val play = Call("play", null)
    private val panel = Call("show_panel", null)
    private val home = Call("set_home", null)
    private fun after(t: Turn, calls: List<Call>, room: Boolean, inFlight: Int = 0) = MediaRule.onToolsDone(MediaRule.onToolCalls(t, calls), room, inFlight)

    @Test fun mediaAloneGoesQuiet() {
        assertTrue(after(Turn(), listOf(yt), room = true).quiet); assertTrue(after(Turn(), listOf(play), room = true).quiet)
        assertFalse(after(Turn(), listOf(yt), room = false).quiet)               // video did not actually start
        assertFalse(after(Turn(), listOf(yt), room = true, inFlight = 1).quiet)  // another tool still running
    }

    @Test fun showPanelAndSetHomeNextToMediaAreIgnored() {
        assertTrue(after(Turn(), listOf(yt, panel), room = true).quiet)
        assertTrue(after(Turn(), listOf(panel, play, home), room = true).quiet)
    }

    @Test fun aLaterMessageOfOnlyPanelOrHomeLeavesQuietAlone() {
        val q = after(Turn(), listOf(yt), room = true); assertTrue(q.quiet)
        assertTrue(after(q, listOf(panel), room = true).quiet)
        assertTrue(after(q, listOf(home), room = true).quiet)
        assertTrue(after(q, listOf(panel, home), room = true).quiet)
    }

    @Test fun panelOrHomeAloneInAFreshTurnIsNotQuiet() {
        assertFalse(after(Turn(), listOf(panel), room = true).quiet)
        assertFalse(after(Turn(), listOf(panel), room = false).quiet)
        assertFalse(after(Turn(), listOf(home), room = true).quiet)
        assertFalse(MediaRule.onToolCalls(Turn(), listOf(panel)).onlyMedia)
    }

    @Test fun anotherRealRequestStillBreaksTheRule() {
        assertFalse(after(Turn(), listOf(Call("get_weather", null), play), room = true).quiet)
        assertFalse(after(Turn(), listOf(yt, Call("get_weather", null), panel), room = true).quiet)
        val q = after(Turn(), listOf(yt), room = true)
        assertFalse(after(q, listOf(Call("get_weather", null)), room = true).quiet)          // a real question after the song: Frizz answers
    }

    @Test fun whatCountsAsMedia() {
        assertTrue(MediaRule.startsMedia("youtube_play", null)); assertTrue(MediaRule.startsMedia("media_control", "pause"))
        assertTrue(MediaRule.startsMedia("play", null)); assertTrue(MediaRule.startsMedia("queue_songs", "play_now")); assertFalse(MediaRule.startsMedia("queue_songs", "add"))
        assertFalse(MediaRule.startsMedia("show_panel", null)); assertFalse(MediaRule.startsMedia("set_home", null))
        assertEquals(setOf("show_panel", "set_home"), MediaRule.NEUTRAL_TOOLS)
    }
}
