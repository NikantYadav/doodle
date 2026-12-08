package dev.frizz.tablet.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.util.Log
import dev.frizz.tablet.service.Phase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Lets a tool that changes the music volume (set_volume) tell the running conversation, so its value wins. */
object DuckBus {
    @Volatile var onToolVolume: ((Int) -> Unit)? = null
}

/**
 * Android side of [DuckPolicy]: audio focus, a short ramp of the music stream, an external-change detector and the persisted
 * record that repairs a crash or kill while the volume was lowered. Timers, alarms and reminders use their own streams and are untouched.
 */
class DuckController(ctx: Context, private val focus: FocusHelper, private val scope: CoroutineScope) {
    private val app = ctx.applicationContext
    private val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val prefs = app.getSharedPreferences("frizz_duck", Context.MODE_PRIVATE)
    private val lock = Any()
    private var policy: DuckPolicy? = null
    private var rampJob: Job? = null
    private var phaseJob: Job? = null
    private var holdJob: Job? = null
    private var receiver: BroadcastReceiver? = null

    init { DuckBus.onToolVolume = { v -> synchronized(lock) { policy?.toolSetsVolume(v); clearRecord() } } }

    private val music = AudioManager.STREAM_MUSIC

    /** Call once at service start: puts the volume back if we died while it was lowered. */
    fun repairOnStart() {
        val o = prefs.getInt("original", -1); val a = prefs.getInt("applied", -1)
        val rec = if (o >= 0 && a >= 0) DuckRecord(o, a) else null
        val fix = DuckPolicy.repair(rec, am.getStreamVolume(music))
        if (fix != null) { Log.w(TAG, "repairing music volume $fix after an unclean end"); setRaw(fix) }
        clearRecord()
    }

    /** The conversation starts: focus FIRST (no delay, before the chime and any network), then the volume cap after the chime. */
    fun begin(mode: DuckMode) {
        synchronized(lock) {
            holdJob?.cancel(); holdJob = null
            finishNow()
            val cur = am.getStreamVolume(music)
            val p = DuckPolicy(mode, am.getStreamMaxVolume(music), fixedVolume = try { am.isVolumeFixed } catch (_: Exception) { false })
            policy = p
            focus.request(p.focusKind())
            val low = p.begin(cur, if (mode == DuckMode.LOWER) otherMediaPlaying() else false)
            if (low != null) {
                saveRecord(cur, low)                 // on disk BEFORE the volume moves, so a kill at any point can be repaired
                registerReceiver()
                rampJob = scope.launch { delay(LOWER_DELAY_MS); ramp(low, requireManaging = true) }
            }
        }
    }

    fun onPhase(phase: Phase) {
        val p: DuckPolicy
        val target: Int
        synchronized(lock) {
            p = policy ?: return
            phaseJob?.cancel(); phaseJob = null
            target = p.targetFor(phase) ?: return
            phaseJob = scope.launch { delay(p.settleMs(phase)); ramp(target, requireManaging = true) }
        }
    }

    fun noteTool(name: String) { synchronized(lock) { policy?.noteTool(name) } }

    /** The conversation is over, however it ended (done, error, cancel, reconnect failure). Safe to call twice. */
    fun end() {
        synchronized(lock) {
            val p = policy ?: return
            policy = null
            phaseJob?.cancel(); rampJob?.cancel(); phaseJob = null; rampJob = null
            unregisterReceiver()
            val restore = p.end(am.getStreamVolume(music))
            if (p.holdFocusAfterEnd()) {
                focus.hold()
                holdJob = scope.launch { delay(HOLD_MS); focus.release() }
            } else focus.release()
            if (restore != null) rampJob = scope.launch { ramp(restore, requireManaging = false); clearRecord() } else clearRecord()
        }
    }

    /** Service stop: synchronous, no ramp. */
    fun shutdown() {
        synchronized(lock) {
            val p = policy
            policy = null
            phaseJob?.cancel(); rampJob?.cancel(); holdJob?.cancel()
            unregisterReceiver()
            if (p != null) p.end(am.getStreamVolume(music))?.let { setRaw(it) }
            finishNow()
            focus.release()
            clearRecord()
        }
    }

    // ---- internals ---------------------------------------------------------------------------------

    /** A ramp of a previous conversation that did not finish: jump to its end value (the persisted original) now. */
    private fun finishNow() {
        val o = prefs.getInt("original", -1)
        rampJob?.cancel(); rampJob = null
        if (o >= 0) {
            val cur = am.getStreamVolume(music)
            if (DuckPolicy.repair(DuckRecord(o, prefs.getInt("applied", o)), cur) != null) setRaw(o)
            clearRecord()
        }
    }

    private suspend fun ramp(target: Int, requireManaging: Boolean) {
        val from = am.getStreamVolume(music)
        if (from == target) return
        val steps = minOf(abs(target - from), 6)
        val dt = (RAMP_MS / steps).coerceAtLeast(20L)
        for (i in 1..steps) {
            val v = from + ((target - from) * i) / steps
            synchronized(lock) {
                val p = policy
                if (requireManaging && (p == null || !p.managing)) return
                val got = setRaw(v)
                p?.wrote(got, android.os.SystemClock.elapsedRealtime())
            }
            if (i < steps) delay(dt)
        }
    }

    /** Sets the stream without the system volume panel; returns the value the stream really has afterwards (absolute-volume outputs round). */
    private fun setRaw(v: Int): Int {
        try { am.setStreamVolume(music, v, 0) } catch (e: Exception) { Log.w(TAG, "setStreamVolume: ${e.message}") }
        return am.getStreamVolume(music)
    }

    private fun saveRecord(original: Int, applied: Int) { prefs.edit().putInt("original", original).putInt("applied", applied).commit() }
    private fun clearRecord() { prefs.edit().remove("original").remove("applied").apply() }

    /** Sampled before the chime: is something other than us really playing? */
    private fun otherMediaPlaying(): Boolean {
        if (am.isMusicActive) return true
        return try {
            am.activePlaybackConfigurations.any {
                val u = it.audioAttributes.usage
                u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME
            }
        } catch (_: Exception) { false }
    }

    private fun registerReceiver() {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getIntExtra(EXTRA_STREAM_TYPE, -1) != music) return
                val v = i.getIntExtra(EXTRA_STREAM_VALUE, -1)
                if (v < 0) return
                synchronized(lock) { if (policy?.observed(v, android.os.SystemClock.elapsedRealtime()) == true) { clearRecord(); Log.d(TAG, "music volume changed by someone else ($v): not touching it any more") } }
            }
        }
        try { app.registerReceiver(r, IntentFilter(VOLUME_CHANGED)); receiver = r } catch (_: Exception) {}
    }

    private fun unregisterReceiver() {
        val r = receiver ?: return
        receiver = null
        try { app.unregisterReceiver(r) } catch (_: Exception) {}
    }

    companion object {
        private const val TAG = "Duck"
        const val LOWER_DELAY_MS = 450L
        const val RAMP_MS = 150L
        const val HOLD_MS = 15_000L
        private const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
    }
}
