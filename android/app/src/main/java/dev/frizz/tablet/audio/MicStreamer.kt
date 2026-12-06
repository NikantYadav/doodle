package dev.frizz.tablet.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log

/**
 * Captures 16 kHz mono PCM16 from the mic in ~100 ms chunks (VOICE_COMMUNICATION source, with AEC/NS if present).
 * Must never overlap with [dev.frizz.tablet.wake.WakeWordEngine]: stop() fully releases the AudioRecord.
 */
class MicStreamer {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_MS = 100
        const val CHUNK_BYTES = SAMPLE_RATE * 2 * CHUNK_MS / 1000 // 3200
        private const val TAG = "MicStreamer"
    }

    @Volatile private var running = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private val effects = mutableListOf<android.media.audiofx.AudioEffect>()

    val isRunning get() = running

    /** Returns false if the mic could not be opened. Callbacks run on the capture thread. */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(onChunk: (ByteArray, Int) -> Unit, onLevel: (Float) -> Unit = {}): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return false
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, CHUNK_BYTES * 4),
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord ctor failed", e); return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return false }
        val sid = rec.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sid)?.also { it.enabled = true; effects += it }
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sid)?.also { it.enabled = true; effects += it }
        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sid)?.also { it.enabled = true; effects += it }
        try { rec.startRecording() } catch (e: Exception) {
            Log.e(TAG, "startRecording failed", e); releaseAll(rec); return false
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { releaseAll(rec); return false }
        record = rec
        running = true
        thread = Thread({
            val buf = ByteArray(CHUNK_BYTES)
            while (running) {
                var off = 0
                while (running && off < CHUNK_BYTES) {
                    val n = rec.read(buf, off, CHUNK_BYTES - off)
                    if (n < 0) { running = false; break }
                    off += n
                }
                if (!running || off < CHUNK_BYTES) break
                onLevel(level(buf, off))
                onChunk(buf, off)
            }
        }, "frizz-mic").also { it.priority = Thread.MAX_PRIORITY; it.start() }
        return true
    }

    @Synchronized
    fun stop() {
        running = false
        val t = thread; thread = null
        if (t != null && t !== Thread.currentThread()) try { t.join(500) } catch (_: InterruptedException) {}
        record?.let { releaseAll(it) }
        record = null
    }

    private fun releaseAll(rec: AudioRecord) {
        effects.forEach { try { it.release() } catch (_: Exception) {} }
        effects.clear()
        try { rec.stop() } catch (_: Exception) {}
        try { rec.release() } catch (_: Exception) {}
    }

    /** RMS of the chunk mapped to 0..1 (sqrt curve so quiet speech still moves the orb). */
    private fun level(b: ByteArray, len: Int): Float {
        var sum = 0.0
        var n = 0
        var i = 0
        while (i + 1 < len) {
            val s = ((b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)).toShort().toInt()
            sum += s.toDouble() * s; n++; i += 2
        }
        if (n == 0) return 0f
        val r = kotlin.math.sqrt(sum / n) / 32768.0
        return kotlin.math.sqrt((r * 6.0).coerceIn(0.0, 1.0)).toFloat()
    }
}
