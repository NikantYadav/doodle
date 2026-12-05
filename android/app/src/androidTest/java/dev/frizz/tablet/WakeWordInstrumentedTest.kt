package dev.frizz.tablet

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.frizz.tablet.wake.WakeModels
import dev.frizz.tablet.wake.WakeSelfTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the real native frontend + the real TFLite runtime + the bundled models on synthetic (piper TTS) clips.
 * Needs a device/emulator with a matching ABI (build with -PwithX86 for an x86_64 emulator).
 */
@RunWith(AndroidJUnit4::class)
class WakeWordInstrumentedTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun run(model: String, wav: String, sens: Float = 0.5f) =
        WakeSelfTest.run(ctx, model, ctx.assets.open("selftest/$wav").use { WakeSelfTest.readWavPcm(it) }, sens)

    @Test fun bundledModelsAreListed() {
        val ids = WakeModels.bundled(ctx).map { it.id }
        assertTrue(ids.toString(), ids.containsAll(listOf("hey_jarvis", "okay_nabu", "alexa", "hey_mycroft")))
        assertEquals("hey_jarvis", ids.first())
    }

    @Test fun heyJarvisDetectedOnce() {
        for (w in listOf("hey_jarvis__lessac_en_US_1.0.wav", "hey_jarvis__alan_en_GB_0.85.wav")) {
            val r = run("hey_jarvis", w)
            assertEquals("$w $r", 1, r.detectionsMs.size)
            assertTrue("$w $r", r.maxProbability >= 250)
        }
    }

    @Test fun otherModelsDetectTheirOwnWord() {
        assertEquals(1, run("okay_nabu", "okay_nabu__ryan_en_US_1.0.wav").detectionsMs.size)
        assertEquals(1, run("alexa", "alexa__lessac_en_US_1.0.wav").detectionsMs.size)
    }

    @Test fun noFalseAlarmOnOtherSpeech() {
        assertEquals(0, run("hey_jarvis", "neg_weather__ryan_en_US_1.0.wav").detectionsMs.size)
        assertEquals(0, run("hey_jarvis", "okay_nabu__ryan_en_US_1.0.wav").detectionsMs.size)
    }

    /** Proves the streaming state (resource variables) really lives across Interpreter.run() calls on this runtime. */
    @Test fun streamingStatePersists() {
        // With state the probability climbs to ~255 on the wake word; a model that lost its state every call never would.
        val r = run("hey_jarvis", "hey_jarvis__lessac_en_US_1.0.wav")
        assertTrue(r.toString(), r.maxProbability > 240)
    }

    @Test fun sensitivityChangesThreshold() {
        val loose = run("hey_jarvis", "neg_travis__lessac_en_US_1.0.wav", 0.9f)
        val tight = run("hey_jarvis", "neg_travis__lessac_en_US_1.0.wav", 0.1f)
        assertTrue("loose=$loose tight=$tight", loose.cutoffU8 < tight.cutoffU8)
        assertEquals(0, tight.detectionsMs.size)
    }
}
