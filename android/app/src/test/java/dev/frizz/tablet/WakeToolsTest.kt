package dev.frizz.tablet

import dev.frizz.tablet.wake.AttemptTracker
import dev.frizz.tablet.wake.WakeAgc
import dev.frizz.tablet.wake.WakeGain
import dev.frizz.tablet.wake.WakeSelfTest
import dev.frizz.tablet.wake.WakeSensitivity
import dev.frizz.tablet.wake.WakeTuning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

class WakeToolsTest {
    private fun tone(n: Int, amp: Int) = ShortArray(n) { (amp * sin(it * 0.3)).toInt().toShort() }
    private fun peakDb(b: ShortArray) = 20 * log10(b.maxOf { abs(it.toInt()) } / 32768.0)

    // ---- gain ---------------------------------------------------------------------------------

    @Test fun fixedGainSaturatesInsteadOfWrapping() {
        val b = shortArrayOf(1000, -1000, 30000, -30000)
        WakeGain.apply(b, 4, 12)
        assertEquals(3981, b[0].toInt()); assertEquals(-3981, b[1].toInt())
        assertEquals(32767, b[2].toInt()); assertEquals(-32768, b[3].toInt())
        val c = shortArrayOf(5, -5); WakeGain.apply(c, 2, 0); assertEquals(5, c[0].toInt())
    }

    @Test fun autoGainRaisesQuietSpeechButNeverAboveCap() {
        val agc = WakeAgc()
        var last = ShortArray(0)
        repeat(400) { last = tone(640, 40); agc.process(last, 640) }   // about 16 s of very quiet input (-62 dBFS peak)
        assertEquals(WakeAgc.CAP_DB, agc.gainDb, 0.01f)
        assertTrue("peak ${peakDb(last)}", peakDb(last) > -62 + 20)
    }

    @Test fun autoGainRisesAtSixDbPerSecondFromZero() {
        val agc = WakeAgc()
        repeat(25) { agc.process(tone(640, 40), 640) }                    // 1 s
        assertEquals(6f, agc.gainDb, 0.5f)
    }

    @Test fun autoGainNeverClipsALoudBurstAndDropsAtOnce() {
        val agc = WakeAgc(WakeAgc.CAP_DB)                                  // fully boosted after a quiet period
        val loud = tone(640, 20000); val ref = loud.copyOf()
        agc.process(loud, 640)
        assertTrue("peak ${peakDb(loud)} dB", peakDb(loud) <= WakeAgc.CEIL_DB + 0.5)
        assertTrue(agc.gainDb < 1f)
        assertTrue(loud.any { abs(it.toInt()) > 0 } && ref[10] != 0.toShort())
    }

    @Test fun autoGainLeavesNormalLoudSpeechAlone() {
        val agc = WakeAgc()
        val b = tone(640, 12000); val ref = b.copyOf()                      // -8.7 dBFS peak: louder than the target
        repeat(50) { agc.process(tone(640, 12000), 640) }
        agc.process(b, 640)
        assertEquals(0f, agc.gainDb, 0.01f)
        assertTrue(b.indices.all { b[it] == ref[it] })
    }

    // ---- sensitivity suggestion -----------------------------------------------------------------

    @Test fun suggestionKeepsSettingsWhenAllAttemptsWake() {
        val s = WakeTuning.suggest(List(10) { 0.99f }, 0.97, 0.87)!!
        assertFalse(s.changes); assertEquals(0.87, s.cutoff, 1e-9); assertEquals(10, s.hitsSuggested)
    }

    @Test fun suggestionLowersTheThresholdForWeakAttempts() {
        val peaks = listOf(0.95f, 0.9f, 0.8f, 0.78f, 0.75f, 0.7f, 0.7f, 0.65f, 0.6f, 0.2f)   // 1 miss allowed
        val s = WakeTuning.suggest(peaks, 0.97, 0.87)!!
        assertTrue(s.changes)
        assertTrue("cutoff ${s.cutoff}", s.cutoff < 0.6 + 1e-9 + 0.0 || s.cutoff in 0.54..0.60)
        assertTrue(s.hitsSuggested >= 9 && s.hitsSuggested > s.hitsNow)
        assertEquals(s.cutoff, WakeSensitivity.effectiveCutoff(0.97, s.sensitivity), 0.01)
        assertTrue("never below 0.6", s.cutoff >= 0.60 - 1e-9)
    }

    @Test fun suggestionAdmitsWhenTheModelDoesNotReactAtAll() {
        val s = WakeTuning.suggest(List(10) { 0.02f }, 0.97, 0.87)!!
        assertTrue(s.note.contains("hardly reacted")); assertEquals(0.60, s.cutoff, 1e-9)
        assertNull(WakeTuning.suggest(emptyList(), 0.97, 0.87))
    }

    // ---- attempt segmentation -------------------------------------------------------------------

    private fun feed(t: AttemptTracker, fromMs: Long, toMs: Long, rms: Float, avg: (Long) -> Int) {
        var x = fromMs; while (x < toMs) { t.onSample(x, rms, avg(x)); x += 50 }
    }

    @Test fun trackerCountsHitsAndSilentMisses() {
        val got = ArrayList<Float>()
        val t = AttemptTracker { p, _ -> got += p }
        feed(t, 0, 3000, -62f) { 0 }
        feed(t, 3000, 3800, -35f) { if (it > 3500) 250 else 5 }          // utterance, model reacts
        feed(t, 3800, 8000, -62f) { 0 }
        feed(t, 8000, 8800, -35f) { 0 }                                    // utterance, model does NOT react
        feed(t, 8800, 13000, -62f) { 0 }
        assertEquals(2, got.size)
        assertEquals(250 / 255f, got[0], 0.01f); assertEquals(0f, got[1], 0.01f)
    }

    @Test fun trackerIgnoresClicksAndLongNoise() {
        val got = ArrayList<Float>()
        val t = AttemptTracker { p, _ -> got += p }
        feed(t, 0, 2000, -62f) { 0 }
        feed(t, 2000, 2100, -30f) { 0 }                                    // 100 ms click
        feed(t, 2100, 6000, -62f) { 0 }
        feed(t, 6000, 14000, -30f) { 0 }                                   // 8 s of loud noise
        feed(t, 14000, 20000, -62f) { 0 }
        assertTrue(got.toString(), got.isEmpty())
    }

    // ---- self-test verdict ----------------------------------------------------------------------

    private fun exp(maxP: Int, avg: Int, det: Int) = WakeSelfTest.Expected("a.wav", "a", maxP, avg, det, 247)
    private fun act(maxP: Int, avg: Int, det: Int) = WakeSelfTest.Result(List(det) { 1000L }, maxP, 100, 4000, 247, avg)

    @Test fun selfTestJudgesTolerancesAndDetections() {
        assertTrue(WakeSelfTest.judge(exp(255, 255, 1), act(253, 252, 1)).ok)
        assertFalse(WakeSelfTest.judge(exp(255, 255, 1), act(180, 150, 0)).ok)
        assertFalse(WakeSelfTest.judge(exp(0, 0, 0), act(0, 0, 1)).ok)
        assertTrue(WakeSelfTest.judge(exp(199, 192, 0), act(199, 190, 0)).ok)
    }

    @Test fun selfTestReportVerdicts() {
        val ok = WakeSelfTest.judge(exp(255, 255, 1), act(255, 255, 1))
        val bad = WakeSelfTest.judge(exp(255, 255, 1), act(0, 0, 0))
        val crash = WakeSelfTest.Row(exp(255, 255, 1), null, "UnsatisfiedLinkError", false, "crashed")
        assertTrue(WakeSelfTest.Report("arm64-v8a", listOf(ok), 50f).verdict.startsWith("PASS"))
        assertTrue(WakeSelfTest.Report("arm64-v8a", listOf(ok, bad), 50f).verdict.contains("ARM build"))
        assertTrue(WakeSelfTest.Report("arm64-v8a", listOf(ok, crash), 50f).verdict.contains("crashed"))
        assertNotNull(WakeSelfTest.Report("x", emptyList(), 0f).verdict)
    }
}
