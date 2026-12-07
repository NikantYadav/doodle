package dev.frizz.tablet.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt

/** Everything one listener needs; read fresh from the settings every time the supervisor (re)opens it. */
class WakeSpec(
    val model: LoadedWakeModel,
    val cutoffU8: Int,
    val source: WakeSource,
    val gainDb: Int,
    /** false = diagnostics probe: keep running through detections and just count them. */
    val endOnWake: Boolean = true,
)

/**
 * One microphone + engine + capture thread. The thread ALWAYS reports why it ended ([ListenerEvents.onEnded]) unless
 * [stop] was requested, and releases the AudioRecord and the engine itself.
 */
class AudioWakeListener private constructor(
    private val rec: AudioRecord,
    private val engine: MicroWakeEngine,
    private val spec: WakeSpec,
    private val events: ListenerEvents,
    private val clock: () -> Long,
    private val log: WakeEventLog,
    private val srcName: String,
    private val extras: List<android.media.audiofx.AudioEffect>,
) : WakeListener {
    companion object {
        private const val TAG = "AudioWakeListener"
        const val RATE = 16000
        /** 40 ms per read. */
        const val FRAME = 640
        /** The auto gain survives listener restarts (a restart must not forget that this room is quiet). */
        @Volatile var lastAutoGain = 0f

        @SuppressLint("MissingPermission")
        fun open(ctx: Context, spec: WakeSpec, events: ListenerEvents, clock: () -> Long, log: WakeEventLog): OpenResult {
            val engine = try {
                MicroWakeEngine(spec.model.bytes, spec.model.manifest, spec.cutoffU8, FRAME)
            } catch (e: WakeModelException) {
                return OpenResult.Fail("Wake word: ${e.message}", fatal = true)
            } catch (e: Throwable) { // includes UnsatisfiedLinkError if a native lib is missing for this ABI
                return OpenResult.Fail("Wake word init failed: ${e.message}", fatal = true)
            }
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // Chosen source first; fall back so a source the firmware refuses never leaves us deaf.
            val order = listOf(spec.source, WakeSource.VOICE_RECOGNITION, WakeSource.MIC).distinct()
            var lastErr = "AudioRecord not initialised"
            for (src in order) {
                var rec: AudioRecord? = null
                try {
                    rec = AudioRecord(src.media, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, FRAME * 2 * 16))
                    if (rec.state != AudioRecord.STATE_INITIALIZED) { lastErr = "${src.id}: not initialised"; rec.release(); continue }
                    val fx = ArrayList<android.media.audiofx.AudioEffect>()
                    if (src.aec) {
                        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true; fx += it }
                        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = true; fx += it }
                    }
                    rec.startRecording()
                    if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        lastErr = "${src.id}: startRecording did not start"; fx.forEach { it.release() }; rec.release(); continue
                    }
                    if (src != spec.source) log.add("source ${spec.source.id} unavailable ($lastErr), using ${src.id}")
                    val l = AudioWakeListener(rec, engine, spec, events, clock, log, src.id, fx)
                    l.begin(ctx)
                    return OpenResult.Ok(l)
                } catch (e: Exception) {
                    lastErr = "${src.id}: ${e.message}"
                    try { rec?.release() } catch (_: Exception) {}
                }
            }
            engine.close()
            return OpenResult.Fail("Mic unavailable ($lastErr)")
        }
    }

    private val agc = WakeAgc(lastAutoGain)
    private val ended = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    @Volatile private var stopRequested = false
    @Volatile private var lastFrameAt = 0L
    @Volatile private var zeroMs = 0L
    @Volatile private var silenced = false
    private var thread: Thread? = null
    private var cbRegistered = false
    private val cb = object : android.media.AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            if (Build.VERSION.SDK_INT < 29) return
            val mine = configs.firstOrNull { it.clientAudioSessionId == rec.audioSessionId } ?: return
            val s = mine.isClientSilenced
            if (s != silenced) { silenced = s; WakeMeter.silenced = s; log.add(if (s) "Android SILENCED this capture (isClientSilenced)" else "capture un-silenced") }
        }
    }

    override fun stats() = ListenerStats(lastFrameAt, zeroMs, silenced)

    private fun begin(ctx: Context) {
        WakeMeter.reset(srcName, spec.cutoffU8)
        WakeMeter.abi = MicroFrontend.loadedAbi()
        if (Build.VERSION.SDK_INT >= 29) {
            try { rec.registerAudioRecordingCallback(ContextCompat.getMainExecutor(ctx), cb); cbRegistered = true } catch (e: Throwable) { log.add("recording callback unavailable: $e") }
        }
        thread = Thread({ loop() }, "frizz-wake").also { it.start() }
    }

    private fun end(reason: EndReason, detail: String) {
        if (!ended.compareAndSet(false, true)) return
        if (!stopRequested) try { events.onEnded(reason, detail) } catch (_: Throwable) {}
    }

    private fun loop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) } catch (_: Throwable) {}
        val buf = ShortArray(FRAME)
        var winStart = clock(); var winFrames = 0; var winProcNs = 0L; var winProcMaxNs = 0L; var winSlices0 = engine.sliceCount
        var emptyReads = 0
        try {
            while (!stopRequested) {
                var off = 0
                while (!stopRequested && off < FRAME) {
                    val n = rec.read(buf, off, FRAME - off)
                    if (n < 0) { end(EndReason.READ_ERROR, "AudioRecord.read returned $n"); return }
                    if (n == 0) { if (++emptyReads > 100) { Thread.sleep(5) }; continue }
                    emptyReads = 0
                    off += n
                }
                if (stopRequested) return
                val now = clock()
                lastFrameAt = now
                // level before gain
                var sum = 0.0; var peak = 0; var allZero = true
                for (i in 0 until FRAME) { val v = buf[i].toInt(); if (v != 0) allZero = false; sum += v.toDouble() * v; val a = if (v < 0) -v else v; if (a > peak) peak = a }
                if (allZero) { zeroMs += 40; WakeMeter.zeroFrames++ } else zeroMs = 0
                WakeMeter.rmsDb = if (allZero) -90f else (20 * log10(sqrt(sum / FRAME) / 32768.0 + 1e-9)).toFloat().coerceAtLeast(-90f)
                WakeMeter.peakDb = if (peak == 0) -90f else (20 * log10(peak / 32768.0)).toFloat()
                if (spec.gainDb == WakePrefs.AUTO) { agc.process(buf, FRAME); lastAutoGain = agc.gainDb; WakeMeter.gainDb = agc.gainDb }
                else { WakeGain.apply(buf, FRAME, spec.gainDb); WakeMeter.gainDb = spec.gainDb.toFloat() }
                val t0 = System.nanoTime()
                val woke = engine.process(buf, FRAME)
                val dt = System.nanoTime() - t0
                winProcNs += dt; if (dt > winProcMaxNs) winProcMaxNs = dt
                WakeMeter.probU8 = engine.lastProbability; WakeMeter.avgU8 = engine.windowAverage; WakeMeter.frames++
                winFrames++
                if (now - winStart >= 1000) {
                    val sec = (now - winStart) / 1000f
                    WakeMeter.framesPerSec = winFrames / sec
                    WakeMeter.audioSecPerSec = winFrames * FRAME / RATE.toFloat() / sec
                    WakeMeter.slicesPerSec = (engine.sliceCount - winSlices0) / sec
                    WakeMeter.procMsAvg = winProcNs / winFrames / 1e6f; WakeMeter.procMsMax = winProcMaxNs / 1e6f
                    winStart = now; winFrames = 0; winProcNs = 0; winProcMaxNs = 0; winSlices0 = engine.sliceCount
                }
                if (woke) {
                    WakeMeter.detections++
                    if (spec.endOnWake) { end(EndReason.WAKE, ""); return }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "wake loop error", e)
            end(EndReason.EXCEPTION, e.toString().take(120))
        } finally {
            releaseAll(closeEngine = true)
        }
    }

    private fun releaseAll(closeEngine: Boolean) {
        if (!released.compareAndSet(false, true)) return
        if (cbRegistered && Build.VERSION.SDK_INT >= 29) try { rec.unregisterAudioRecordingCallback(cb) } catch (_: Throwable) {}
        extras.forEach { try { it.release() } catch (_: Throwable) {} }
        try { rec.stop() } catch (_: Throwable) {}
        try { rec.release() } catch (_: Throwable) {}
        if (closeEngine) try { engine.close() } catch (_: Throwable) {}
        WakeMeter.active = false
    }

    override fun stop(): Boolean {
        stopRequested = true
        ended.set(true)
        val t = thread
        if (t == null || t === Thread.currentThread()) { releaseAll(true); return true }
        try { t.join(1500) } catch (_: InterruptedException) {}
        if (t.isAlive) {
            // Wedged in read() or in the model: take the microphone away from under it.
            try { rec.stop() } catch (_: Throwable) {}
            try { t.join(500) } catch (_: InterruptedException) {}
            if (t.isAlive) { releaseAll(closeEngine = false); return false }
        }
        releaseAll(true)
        return true
    }
}
