package dev.frizz.tablet

import dev.frizz.tablet.wake.MicroWakeDetector
import dev.frizz.tablet.wake.WakeManifest
import dev.frizz.tablet.wake.WakeModelException
import dev.frizz.tablet.wake.WakeSensitivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class WakeWordTest {
    private val assets = File("src/main/assets/wakewords")

    // ---- manifests / bundled assets (the real files that ship in the APK) -----------------------------

    @Test fun bundledModelsAreRealTfliteWithValidManifests() {
        val expected = mapOf("hey_jarvis" to 247, "okay_nabu" to 247, "alexa" to 229, "hey_mycroft" to 242)
        for ((id, u8) in expected) {
            val tflite = File(assets, "$id.tflite").readBytes()
            assertTrue("$id has TFL3 magic", WakeManifest.looksLikeTflite(tflite))
            val m = WakeManifest.parse(File(assets, "$id.json").readText())
            assertEquals(5, m.slidingWindowSize)
            assertEquals(10, m.featureStepMs)
            assertEquals("$id cutoff in uint8 as ESPHome int(cutoff*255)", u8, WakeSensitivity.cutoffU8(m.probabilityCutoff))
        }
        assertEquals("Hey Jarvis", WakeManifest.parse(File(assets, "hey_jarvis.json").readText()).wakeWord)
    }

    @Test fun manifestRejectsGarbage() {
        for (bad in listOf("not json", "{}", """{"micro":{}}""", """{"micro":{"probability_cutoff":1.5}}""",
            """{"micro":{"probability_cutoff":0.9,"sliding_window_size":0}}""",
            """{"micro":{"probability_cutoff":0.9,"feature_step_size":5}}""")) {
            try { WakeManifest.parse(bad); fail("should reject: $bad") } catch (_: WakeModelException) {}
        }
        val ok = WakeManifest.parse("""{"wake_word":"Hey Frizz","micro":{"probability_cutoff":0.9}}""")
        assertEquals(5, ok.slidingWindowSize); assertEquals(10, ok.featureStepMs)
    }

    @Test fun tfliteMagicCheck() {
        assertFalse(WakeManifest.looksLikeTflite(ByteArray(4096)))
        assertFalse(WakeManifest.looksLikeTflite(ByteArray(10)))
        val b = ByteArray(4096); "TFL3".forEachIndexed { i, c -> b[4 + i] = c.code.toByte() }
        assertTrue(WakeManifest.looksLikeTflite(b))
    }

    // ---- sensitivity -> cutoff --------------------------------------------------------------------------

    @Test fun sensitivityMapsAroundDefaultCutoff() {
        // middle = manifest cutoff minus the bundled shift (hey_jarvis 0.97 -> 0.87); custom models keep their own
        assertEquals(0.87, WakeSensitivity.effectiveCutoff(0.97, 0.5f), 1e-9)
        assertEquals(0.97, WakeSensitivity.effectiveCutoff(0.97, 0.5f, shift = 0.0), 1e-9)
        assertEquals(221, WakeSensitivity.cutoffU8(WakeSensitivity.effectiveCutoff(0.97, 0.5f)))
        // wide, useful range: left end almost never wakes, right end wakes at half-confidence
        assertEquals(0.995, WakeSensitivity.effectiveCutoff(0.97, 0f), 1e-9)
        assertEquals(0.50, WakeSensitivity.effectiveCutoff(0.97, 1f), 1e-9)
        assertEquals(0.5, WakeSensitivity.effectiveCutoff(0.55, 1f), 1e-9)
        // monotonic (higher sensitivity never raises the cutoff)
        var prev = 2.0
        for (i in 0..40) { val c = WakeSensitivity.effectiveCutoff(0.9, i / 40f); assertTrue(c <= prev); prev = c }
        assertEquals(229, WakeSensitivity.cutoffU8(0.9))
    }

    @Test fun sensitivityInverseRoundTrips() {
        for (c in listOf(0.99, 0.95, 0.87, 0.8, 0.7, 0.6, 0.5)) {
            val s = WakeSensitivity.sensitivityFor(0.97, c)
            assertEquals("cutoff $c", c, WakeSensitivity.effectiveCutoff(0.97, s), 1e-4)
        }
    }

    // ---- detector vs. golden sequences produced by the reference pipeline (tools/wake/make_golden.py) -------

    private class Golden(val window: Int, val cutoff: Int, val stride: Int, val probs: List<Int>, val detections: List<Int>)

    private fun golden(name: String): Golden {
        val lines = javaClass.getResourceAsStream("/golden/$name.txt")!!.bufferedReader().readLines()
        val head = lines[0].split(' ').associate { it.substringBefore('=') to it.substringAfter('=').toInt() }
        fun list(prefix: String) = lines.first { it.startsWith(prefix) }.substringAfter('=').split(',').filter { it.isNotBlank() }.map { it.toInt() }
        return Golden(head["window"]!!, head["cutoff"]!!, head["stride"]!!, list("probs"), list("detections"))
    }

    private fun replay(g: Golden, cutoff: Int = g.cutoff): List<Int> {
        val d = MicroWakeDetector(g.window, cutoff)
        val hits = ArrayList<Int>()
        // one call per 10 ms slice; the model produces a new probability on every stride-th slice
        for (k in g.probs.indices) {
            for (s in 0 until g.stride) {
                val slice = k * g.stride + s
                val p = if (s == g.stride - 1) g.probs[k] else MicroWakeDetector.NO_PROBABILITY
                if (d.onSlice(p)) hits += slice
            }
        }
        return hits
    }

    @Test fun detectorMatchesReferenceOnGoldenSequences() {
        val names = listOf(
            "hey_jarvis__hey_jarvis__lessac_en_US_1.0", "hey_jarvis__hey_jarvis__alan_en_GB_0.85",
            "hey_jarvis__neg_weather__ryan_en_US_1.0", "hey_jarvis__neg_travis__lessac_en_US_1.0",
            "hey_jarvis__neg_travis__lessac_en_US_1.0__cut60", "okay_nabu__okay_nabu__ryan_en_US_1.0",
            "alexa__alexa__lessac_en_US_1.0",
        )
        for (n in names) {
            val g = golden(n)
            assertEquals(n, g.detections, replay(g))
        }
        assertEquals(1, golden("hey_jarvis__hey_jarvis__lessac_en_US_1.0").detections.size)
        assertTrue(golden("hey_jarvis__neg_weather__ryan_en_US_1.0").detections.isEmpty())
    }

    @Test fun raisingTheCutoffSuppressesDetection() {
        val g = golden("hey_jarvis__hey_jarvis__lessac_en_US_1.0")
        assertEquals(1, replay(g).size)
        assertEquals(0, replay(g, cutoff = 255).size) // sum can never exceed 255 * window
    }

    // ---- warm-up / refractory behaviour -----------------------------------------------------------------

    @Test fun warmupBlocksDetectionForFirstSecond() {
        val d = MicroWakeDetector(5, 200, warmupSlices = 100)
        var first = -1
        for (slice in 0 until 400) {
            // a model that screams "wake word" from the very first invoke
            val p = if (slice % 3 == 2) 255 else MicroWakeDetector.NO_PROBABILITY
            // above the cutoff the warm-up counter never advances (ESPHome behaviour), so use low value during warm-up
            if (d.onSlice(if (slice < 150 && p != -1) 10 else p) && first < 0) first = slice
        }
        assertTrue("first detection at slice $first", first >= 100)
    }

    @Test fun shortWarmupDoesNotDropAWordSaidRightAfterStart() {
        // regression for the 1 s start-up block: a hot model during the block used to swallow the phrase entirely
        fun firstHit(det: MicroWakeDetector): Int {
            for (slice in 0 until 300) {
                val hot = slice in 40..90 // the model peaks at the END of a word that began right after the start
                if (det.onSlice(if (slice % 3 == 2) (if (hot) 255 else 3) else -1)) return slice
            }
            return -1
        }
        assertTrue("default warm-up still catches it", firstHit(MicroWakeDetector(5, 200)) in 40..110)
        assertEquals("ESPHome's 1 s block drops it", -1, firstHit(MicroWakeDetector(5, 200, warmupSlices = 100)))
    }

    @Test fun refractoryPeriodAfterDetection() {
        val d = MicroWakeDetector(5, 200)
        val hits = ArrayList<Int>()
        for (slice in 0 until 120) d.onSlice(if (slice % 3 == 2) 5 else -1)      // finish the warm-up on quiet audio
        // constantly-hot model afterwards
        for (slice in 120 until 1000) if (d.onSlice(if (slice % 3 == 2) 255 else -1)) hits += slice
        // After a hit the counter is -100 and only advances while the newest probability is BELOW the cutoff,
        // so a model that stays hot cannot re-trigger.
        assertEquals(hits.toString(), 1, hits.size)
        // Once the model quiets down for >= 100 slices a new word is accepted again.
        for (slice in 1000 until 1200) d.onSlice(if (slice % 3 == 2) 5 else -1)
        var again = false
        for (slice in 1200 until 1400) if (d.onSlice(if (slice % 3 == 2) 255 else -1)) again = true
        assertTrue(again)
    }
}
