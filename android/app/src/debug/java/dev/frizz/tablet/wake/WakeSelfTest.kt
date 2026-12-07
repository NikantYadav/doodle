package dev.frizz.tablet.wake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug-only: runs a WAV through exactly the engine the live microphone path uses and logs the result. (The engine
 * side, [WakeSelfTest], is in main so the Wake diagnostics screen can use it too.)
 *
 *   adb shell am broadcast -a dev.frizz.tablet.debug.WAKE_SELFTEST -p dev.frizz.tablet \
 *       --es model hey_jarvis --es wav hey_jarvis__lessac_en_US_1.0.wav
 *   adb logcat -s WakeSelfTest
 *
 * `wav` is looked up in assets/selftest/; an absolute path also works. With no `wav` extra the whole self-test runs.
 */
class WakeSelfTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val model = intent.getStringExtra("model") ?: WakeModels.DEFAULT
        val wav = intent.getStringExtra("wav")
        val sens = intent.getFloatExtra("sensitivity", WakeSensitivity.DEFAULT)
        try {
            if (wav == null) {
                val r = WakeSelfTest.runAll(context, model)
                r.rows.forEach { Log.i("WakeSelfTest", "${it.exp.file}: ok=${it.ok} ${it.note} actual=${it.actual}") }
                Log.i("WakeSelfTest", "abi=${r.abi} speed=${"%.0f".format(r.speedX)}x realtime -> ${r.verdict}")
                return
            }
            val stream = if (wav.startsWith("/")) java.io.File(wav).inputStream() else context.assets.open("selftest/$wav")
            val r = WakeSelfTest.run(context, model, stream.use { WakeSelfTest.readWavPcm(it) }, sens)
            Log.i("WakeSelfTest", "model=$model wav=$wav -> detections=${r.detectionsMs} maxProb=${r.maxProbability} " +
                "invokes=${r.invokes} audioMs=${r.audioMs} cutoffU8=${r.cutoffU8}")
        } catch (e: Throwable) {
            Log.e("WakeSelfTest", "self-test failed", e)
        }
    }
}
