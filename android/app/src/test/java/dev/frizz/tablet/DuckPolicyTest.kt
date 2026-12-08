package dev.frizz.tablet

import dev.frizz.tablet.audio.DuckMode
import dev.frizz.tablet.audio.DuckPolicy
import dev.frizz.tablet.audio.DuckRecord
import dev.frizz.tablet.audio.FocusKind
import dev.frizz.tablet.audio.MusicIntent
import dev.frizz.tablet.audio.MusicTools
import dev.frizz.tablet.service.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuckPolicyTest {
    private fun lower(max: Int = 15, fixed: Boolean = false) = DuckPolicy(DuckMode.LOWER, max, fixed)

    @Test fun focusKindPerMode() {
        assertEquals(FocusKind.MAY_DUCK, lower().focusKind())
        assertEquals(FocusKind.TRANSIENT, DuckPolicy(DuckMode.PAUSE, 15).focusKind())
        assertEquals(FocusKind.NONE, DuckPolicy(DuckMode.NONE, 15).focusKind())
        assertEquals(DuckMode.LOWER, DuckMode.of(null)); assertEquals(DuckMode.PAUSE, DuckMode.of("pause"))
    }

    @Test fun lowersOnlyWhenOtherMediaPlays() {
        assertNull(lower().begin(12, otherMediaPlaying = false))
        assertEquals(3, lower().begin(12, true))
    }

    @Test fun neverTouchesPauseNoneFixedOrAlreadyQuiet() {
        assertNull(DuckPolicy(DuckMode.PAUSE, 15).begin(12, true))
        assertNull(DuckPolicy(DuckMode.NONE, 15).begin(12, true))
        assertNull(lower(fixed = true).begin(12, true))
        assertNull(lower().begin(3, true))          // already at or under the cap
        assertNull(lower().begin(0, true))
    }

    @Test fun listeningLowSpeakingRestoredThinkingHolds() {
        val p = lower(); p.begin(12, true); p.wrote(3)
        assertEquals(3, p.targetFor(Phase.LISTENING))
        assertNull(p.targetFor(Phase.THINKING))
        assertEquals(12, p.targetFor(Phase.SPEAKING))
        assertNull(p.targetFor(Phase.IDLE)); assertNull(p.targetFor(Phase.ERROR))
        assertTrue(p.settleMs(Phase.SPEAKING) < p.settleMs(Phase.LISTENING))   // restore fast for speech, lower reluctantly: no pumping
    }

    @Test fun restoresAtEnd() {
        val p = lower(); p.begin(12, true); p.wrote(3, 100)
        assertEquals(12, p.end(3))
        assertFalse(p.active)
    }

    @Test fun nothingToRestoreIfAlreadyBackAtOriginalOrNeverLowered() {
        val p = lower(); p.begin(12, true); p.wrote(12, 100)   // speaking when the session ended
        assertNull(p.end(12))
        val q = lower(); q.begin(12, false)
        assertNull(q.end(12))
    }

    @Test fun hardwareKeyDuringConversationWins() {
        val p = lower(); p.begin(12, true); p.wrote(3, 0)
        assertTrue(p.observed(8, 5_000))          // user pressed volume up
        assertNull(p.targetFor(Phase.SPEAKING))    // we stop managing
        assertNull(p.end(8))                       // and never restore over it
        assertEquals(8, p.userVolume)
    }

    @Test fun volumeChangeNoticedOnlyAtEndIsAlsoRespected() {
        val p = lower(); p.begin(12, true); p.wrote(3, 0)
        assertNull(p.end(9))                       // somebody set 9 and the broadcast has not arrived yet
    }

    @Test fun setVolumeToolWins() {
        val p = lower(); p.begin(12, true); p.wrote(3, 0)
        p.toolSetsVolume(10)
        assertNull(p.targetFor(Phase.SPEAKING)); assertNull(p.end(10)); assertEquals(10, p.userVolume)
    }

    @Test fun ownRampEchoesAreNotExternalChanges() {
        val p = lower(); p.begin(12, true)
        p.wrote(10, 0); p.wrote(8, 30); p.wrote(6, 60); p.wrote(3, 90)
        assertFalse(p.observed(10, 400))           // late broadcast of an early ramp step
        assertFalse(p.observed(6, 500))
        assertFalse(p.observed(4, 600))            // absolute-volume rounding, one step off
        assertTrue(p.observed(5, 5_000))           // much later a value that matches nothing recent
    }

    @Test fun userPausedMusicIsNotResumedByReleasingFocus() {
        val p = lower(); p.begin(12, true)
        p.noteTool("pause")
        assertEquals(MusicIntent.PAUSED, p.intent)
        assertTrue(p.holdFocusAfterEnd())
        val q = DuckPolicy(DuckMode.PAUSE, 15); q.begin(10, true); q.noteTool("pause")
        assertTrue(q.holdFocusAfterEnd())
    }

    @Test fun playingAfterPauseOrNoCommandReleasesNormally() {
        val p = lower(); p.begin(12, true)
        assertFalse(p.holdFocusAfterEnd())
        p.noteTool("pause"); p.noteTool("play")      // "pause ... no, play X": the last command wins
        assertEquals(MusicIntent.PLAYING, p.intent)
        assertFalse(p.holdFocusAfterEnd())
        p.noteTool("get_weather"); p.noteTool("media_control")
        assertEquals(MusicIntent.PLAYING, p.intent)
        assertFalse(DuckPolicy(DuckMode.NONE, 15).also { it.begin(9, true); it.noteTool("pause") }.holdFocusAfterEnd())
    }

    @Test fun musicToolMapping() {
        assertEquals(MusicIntent.PAUSED, MusicTools.intentOf("pause"))
        for (t in listOf("play", "resume", "next", "previous", "play_my_playlist")) assertEquals(t, MusicIntent.PLAYING, MusicTools.intentOf(t))
        for (t in listOf("set_spotify_volume", "whats_playing", "media_control", "set_volume")) assertEquals(t, MusicIntent.NONE, MusicTools.intentOf(t))
    }

    @Test fun repairAfterCrashWhileLowered() {
        assertEquals(12, DuckPolicy.repair(DuckRecord(12, 3), current = 3))
        assertEquals(12, DuckPolicy.repair(DuckRecord(12, 3), current = 11))   // killed in the middle of the ramp
        assertNull(DuckPolicy.repair(DuckRecord(12, 3), current = 13))     // louder than before: the user changed it, leave it
        assertNull(DuckPolicy.repair(DuckRecord(12, 3), current = 0))      // muted by the user: leave it
        assertNull(DuckPolicy.repair(DuckRecord(12, 12), current = 12))    // we were not lowered
        assertNull(DuckPolicy.repair(null, 5))
    }

    @Test fun capIsLowAndNeverZero() {
        assertEquals(3, lower(15).cap()); assertEquals(1, lower(3).cap()); assertEquals(20, lower(100).cap())
    }

    @Test fun twoConversationsDoNotLeakState() {
        val p = lower(); p.begin(12, true); p.wrote(3, 0); p.observed(9, 9_000)
        p.end(9)
        assertEquals(3, p.begin(10, true))          // a new conversation re-arms the policy
        assertTrue(p.managing)
    }

    @Test fun onlyCallsThatReallyStartASongEndTheConversation() {
        val m = dev.frizz.tablet.audio.MusicTools
        for (t in listOf("play", "resume", "next", "previous", "play_my_playlist")) org.junit.Assert.assertTrue(t, m.startsMusic(t, null))
        org.junit.Assert.assertTrue(m.startsMusic("queue_songs", "play_now")); org.junit.Assert.assertTrue(m.startsMusic("recommend", "play"))
        for ((t, a) in listOf("queue_songs" to "add", "queue_songs" to "show", "recommend" to "just_tell", "recommend" to null, "pause" to null, "whats_playing" to null))
            org.junit.Assert.assertFalse("$t $a", m.startsMusic(t, a))
    }
}
