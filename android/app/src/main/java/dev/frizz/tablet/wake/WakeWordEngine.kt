package dev.frizz.tablet.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import dev.frizz.tablet.data.Settings

/**
 * microWakeWord (ESPHome's open-source TFLite wake word models) with our own AudioRecord loop, so that the mic is
 * held ONLY while listening for the wake word and is fully released in stop() before a live session opens its own
 * AudioRecord. Everything runs offline; no keys or accounts.
 */
class WakeWordEngine(private val ctx: Context) {
    companion object {
        private const val TAG = "WakeWordEngine"
        private const val RATE = 16000
        /** 40 ms per read. */
        private const val FRAME = 640
    }

    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile var label: String = ""
        private set

    val isRunning get() = running

    /** Returns null on success or a human readable error. */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(s: Settings, onSilent: () -> Unit = {}, onWake: () -> Unit): String? {
        if (running) return null
        // A fresh engine (new Interpreter => zeroed streaming state, new detector => 1 s warm-up) on every start.
        val engine = try {
            val m = WakeModels.load(ctx, s.wakeWord)
            label = m.manifest.wakeWord
            val cutoff = WakeSensitivity.effectiveCutoff(m.manifest.probabilityCutoff, s.wakeSensitivity)
            MicroWakeEngine(m.bytes, m.manifest, WakeSensitivity.cutoffU8(cutoff), FRAME)
        } catch (e: WakeModelException) {
            Log.e(TAG, "wake word init failed", e)
            return "Wake word: ${e.message}"
        } catch (e: Throwable) { // includes UnsatisfiedLinkError if a native lib is missing for this ABI
            Log.e(TAG, "wake word init failed", e)
            return "Wake word init failed: ${e.message}"
        }

        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, FRAME * 2 * 8),
            )
        } catch (e: Exception) { engine.close(); return "Mic unavailable: ${e.message}" }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release(); engine.close(); return "Mic unavailable (AudioRecord not initialised)"
        }
        try { rec.startRecording() } catch (e: Exception) {
            rec.release(); engine.close(); return "Mic unavailable: ${e.message}"
        }
        running = true
        thread = Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) } catch (_: Throwable) {}
            val buf = ShortArray(FRAME)
            var zeroFrames = 0
            var silentReported = false
            val silentLimit = RATE / FRAME * 3 // ~3 s of digital silence => mic is being silenced by the OS
            try {
                while (running) {
                    var off = 0
                    while (running && off < FRAME) {
                        val n = rec.read(buf, off, FRAME - off)
                        if (n < 0) { running = false; break }
                        off += n
                    }
                    if (!running) break
                    if (!silentReported) {
                        if (buf.all { it.toInt() == 0 }) {
                            if (++zeroFrames >= silentLimit) { silentReported = true; onSilent() }
                        } else zeroFrames = 0
                    }
                    if (engine.process(buf, FRAME)) {
                        running = false
                        onWake()
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "wake loop error", e)
            } finally {
                running = false
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
                engine.close()
            }
        }, "frizz-wake").also { it.start() }
        return null
    }

    /** Blocks (briefly) until the AudioRecord is released. */
    @Synchronized
    fun stop() {
        running = false
        val t = thread; thread = null
        if (t != null && t !== Thread.currentThread()) try { t.join(1000) } catch (_: InterruptedException) {}
    }
}
