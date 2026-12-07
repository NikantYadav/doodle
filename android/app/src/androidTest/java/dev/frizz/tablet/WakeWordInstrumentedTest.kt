package dev.frizz.tablet

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.wake.WakeModels
import dev.frizz.tablet.wake.WakeSelfTest
import dev.frizz.tablet.wake.WakeState
import dev.frizz.tablet.wake.WakeWordEngine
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

    /** The on-device self-test (what the diagnostics screen runs): host reference == this device on every bundled clip. */
    @Test fun selfTestMatchesHostReference() {
        val r = WakeSelfTest.runAll(ctx)
        assertTrue(r.verdict + " " + r.rows.filter { !it.ok }.map { it.exp.file + ": " + it.note + it.error }, r.allOk)
        assertTrue(r.rows.size >= 8)
    }

    /**
     * Real AudioRecord + supervisor: the engine must open, tell the truth about what it hears (LISTENING with frames, or
     * SILENCED when the emulator mic is all zero), release the mic on stop() and be restartable straight away.
     */
    @Test fun listenerReportsHonestStateAndReleasesTheMic() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(ctx.packageName, android.Manifest.permission.RECORD_AUDIO)
        val engine = WakeWordEngine(ctx)
        val s = SettingsStore.get(ctx).current
        repeat(3) { round ->
            engine.start(s) { }
            var st = engine.health.value.state
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 9000 && st != WakeState.LISTENING && st != WakeState.SILENCED) { Thread.sleep(100); st = engine.health.value.state }
            assertTrue("round $round state $st", st == WakeState.LISTENING || st == WakeState.SILENCED)
            engine.stop()
            assertEquals(WakeState.OFF, engine.health.value.state)
            // the microphone is free again immediately
            val rec = android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC, 16000, android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT, 4096)
            assertEquals(android.media.AudioRecord.STATE_INITIALIZED, rec.state); rec.release()
        }
    }
}
