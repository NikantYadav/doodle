package dev.frizz.tablet.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Streams 24 kHz mono PCM16 (Gemini output) through an AudioTrack on a dedicated writer thread. */
class PcmPlayer {
    companion object {
        const val SAMPLE_RATE = 24_000
    }

    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var track: AudioTrack? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var framesWritten = 0L
    @Volatile private var lastAudioAt = 0L
    @Volatile private var epoch = 0

    /** True while queued or buffered audio is still audible (or finished < 250 ms ago, covering echo tail). */
    val isPlaying: Boolean
        get() {
            val t = track ?: return false
            if (queue.isNotEmpty()) return true
            val pending = framesWritten - (try { t.playbackHeadPosition.toLong() and 0xFFFFFFFFL } catch (_: Exception) { framesWritten })
            if (pending > 0) return true
            return SystemClock.elapsedRealtime() - lastAudioAt < 250
        }

    /** Elapsed-realtime ms of the most recent audio activity (enqueue or while draining). */
    val lastActivityAt: Long get() = if (isPlaying) SystemClock.elapsedRealtime() else lastAudioAt

    @Synchronized
    fun start() {
        if (running) return
        val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, SAMPLE_RATE / 2 * 2)) // >= 0.5 s
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.play()
        track = t
        framesWritten = 0
        running = true
        queue.clear()
        val myEpoch = ++epoch
        thread = Thread({
            while (running && myEpoch == epoch) {
                val chunk = try { queue.poll(100, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break } ?: continue
                try {
                    var off = 0
                    while (off < chunk.size && running && myEpoch == epoch) {
                        val n = t.write(chunk, off, chunk.size - off) // blocking
                        if (n <= 0) break
                        off += n
                        framesWritten += n / 2
                    }
                    lastAudioAt = SystemClock.elapsedRealtime()
                } catch (_: Exception) { break }
            }
        }, "frizz-pcm-out").also { it.start() }
    }

    fun write(pcm: ByteArray) {
        if (!running) start()
        lastAudioAt = SystemClock.elapsedRealtime()
        queue.offer(pcm)
    }

    /** Drop everything queued/buffered immediately (barge-in / interrupted). */
    @Synchronized
    fun flush() {
        queue.clear()
        val t = track ?: return
        try {
            t.pause(); t.flush(); t.play()
        } catch (_: Exception) {}
        framesWritten = 0
    }

    @Synchronized
    fun stop() {
        running = false
        epoch++
        queue.clear()
        val t = track; track = null
        thread?.let { th -> if (th !== Thread.currentThread()) try { th.join(300) } catch (_: Exception) {} }
        thread = null
        t?.let {
            try { it.pause(); it.flush(); it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
    }
}
