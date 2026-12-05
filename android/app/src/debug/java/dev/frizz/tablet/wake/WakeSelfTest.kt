package dev.frizz.tablet.wake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.InputStream

/**
 * Debug-only: runs a WAV (16 kHz mono PCM16) through exactly the same engine the live microphone path uses
 * (JNI frontend -> TFLite streaming model -> ESPHome detector) and reports detections. No microphone involved.
 *
 *   adb shell am broadcast -a dev.frizz.tablet.debug.WAKE_SELFTEST -p dev.frizz.tablet \
 *       --es model hey_jarvis --es wav hey_jarvis__lessac_en_US_1.0.wav
 *   adb logcat -s WakeSelfTest
 *
 * `wav` is looked up in assets/selftest/ (debug builds bundle a few synthetic clips); an absolute path also works.
 */
object WakeSelfTest {
    data class Result(val detectionsMs: List<Long>, val maxProbability: Int, val invokes: Long, val audioMs: Long, val cutoffU8: Int)

    fun readWavPcm(input: InputStream): ShortArray {
        val b = input.readBytes()
        require(b.size > 44 && String(b, 0, 4) == "RIFF") { "not a WAV" }
        var p = 12
        var rate = 0; var ch = 0; var bits = 0
        while (p + 8 <= b.size) {
            val id = String(b, p, 4)
            val size = (b[p + 4].toInt() and 0xFF) or ((b[p + 5].toInt() and 0xFF) shl 8) or
                ((b[p + 6].toInt() and 0xFF) shl 16) or ((b[p + 7].toInt() and 0xFF) shl 24)
            if (id == "fmt ") {
                ch = (b[p + 10].toInt() and 0xFF) or ((b[p + 11].toInt() and 0xFF) shl 8)
                rate = (b[p + 12].toInt() and 0xFF) or ((b[p + 13].toInt() and 0xFF) shl 8) or ((b[p + 14].toInt() and 0xFF) shl 16)
                bits = (b[p + 22].toInt() and 0xFF) or ((b[p + 23].toInt() and 0xFF) shl 8)
            } else if (id == "data") {
                require(rate == 16000 && ch == 1 && bits == 16) { "need 16 kHz mono 16-bit, got $rate/$ch/$bits" }
                val n = minOf(size, b.size - p - 8) / 2
                return ShortArray(n) { i -> ((b[p + 8 + 2 * i].toInt() and 0xFF) or (b[p + 9 + 2 * i].toInt() shl 8)).toShort() }
            }
            p += 8 + size + (size and 1)
        }
        error("no data chunk")
    }

    fun run(ctx: Context, modelId: String, pcm: ShortArray, sensitivity: Float = WakeSensitivity.DEFAULT, chunk: Int = 640): Result {
        val m = WakeModels.load(ctx, modelId)
        val cutoffU8 = WakeSensitivity.cutoffU8(WakeSensitivity.effectiveCutoff(m.manifest.probabilityCutoff, sensitivity))
        val dets = ArrayList<Long>()
        MicroWakeEngine(m.bytes, m.manifest, cutoffU8, chunk).use { e ->
            val buf = ShortArray(chunk)
            var fed = 0
            while (fed < pcm.size) {
                val n = minOf(chunk, pcm.size - fed)
                System.arraycopy(pcm, fed, buf, 0, n)
                fed += n
                if (e.process(buf, n)) dets += fed * 1000L / 16000
            }
            return Result(dets, e.maxProbability, e.invokeCount, pcm.size * 1000L / 16000, cutoffU8)
        }
    }
}

class WakeSelfTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val model = intent.getStringExtra("model") ?: WakeModels.DEFAULT
        val wav = intent.getStringExtra("wav") ?: "hey_jarvis__lessac_en_US_1.0.wav"
        val sens = intent.getFloatExtra("sensitivity", WakeSensitivity.DEFAULT)
        try {
            val stream = if (wav.startsWith("/")) java.io.File(wav).inputStream() else context.assets.open("selftest/$wav")
            val r = WakeSelfTest.run(context, model, stream.use { WakeSelfTest.readWavPcm(it) }, sens)
            Log.i("WakeSelfTest", "model=$model wav=$wav -> detections=${r.detectionsMs} maxProb=${r.maxProbability} " +
                "invokes=${r.invokes} audioMs=${r.audioMs} cutoffU8=${r.cutoffU8}")
        } catch (e: Throwable) {
            Log.e("WakeSelfTest", "self-test failed", e)
        }
    }
}
