package dev.frizz.tablet.wake

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.util.Log
import androidx.core.content.ContextCompat
import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.ui.MainActivity
import kotlinx.coroutines.flow.StateFlow

/** Process-wide hooks used by the diagnostics screen. */
object WakeRuntime {
    @Volatile var engine: WakeWordEngine? = null
    @Volatile private var inited = false
    val log: WakeEventLog get() = WakeEventLog.global

    @Synchronized fun init(ctx: Context) {
        if (inited) return
        inited = true
        WakeEventLog.global = WakeEventLog(java.io.File(ctx.applicationContext.filesDir, "wake-events.log"))
        log.add("---- process started (pid ${android.os.Process.myPid()}) ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} " +
            "abis=${Build.SUPPORTED_ABIS.joinToString("/")} ----")
    }
}

/**
 * microWakeWord (ESPHome's open-source TFLite wake word models) with our own AudioRecord loop, so that the mic is held
 * ONLY while listening for the wake word and is fully released in [stop] before a live session opens its own
 * AudioRecord. The actual lifecycle (restart after death, watchdog, backoff) lives in [WakeSupervisor]; this class is
 * the Android glue and keeps the old API (start/stop/isRunning/label).
 */
class WakeWordEngine(private val ctx: Context) {
    companion object { private const val TAG = "WakeWordEngine" }

    private val app = ctx.applicationContext
    private val store = SettingsStore.get(app)
    private val prefs = WakePrefs(app)
    private val exec = ThreadWakeExecutor()
    @Volatile var label: String = ""
        private set

    private val supervisor: WakeSupervisor

    init {
        WakeRuntime.init(app)
        supervisor = WakeSupervisor(exec, ::openListener, WakeRuntime.log) { label }
        WakeRuntime.engine = this
    }

    /** What the listener REALLY does; drive the UI from this, never from "start() returned null". */
    val health: StateFlow<WakeHealth> get() = supervisor.health
    val isRunning get() = supervisor.isRunning

    private fun hasMic() = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openListener(events: ListenerEvents): OpenResult {
        if (!hasMic()) return OpenResult.Fail("Microphone permission missing")
        val s = store.current
        val m = try { WakeModels.load(app, s.wakeWord) } catch (e: WakeModelException) { return OpenResult.Fail("Wake word: ${e.message}", fatal = true) }
        label = m.manifest.wakeWord
        val cutoff = WakeSensitivity.effectiveCutoff(m.manifest.probabilityCutoff, s.wakeSensitivity, WakeSensitivity.shiftFor(m.id))
        val spec = WakeSpec(m, WakeSensitivity.cutoffU8(cutoff), prefs.source, prefs.gainDb)
        WakeRuntime.log.add("open: model=${m.id} cutoff=${"%.3f".format(cutoff)} (${spec.cutoffU8}/255) source=${spec.source.id} gain=${WakePrefs.gainLabel(spec.gainDb)}")
        return AudioWakeListener.open(app, spec, events, exec::now, WakeRuntime.log)
    }

    /** Returns null when listening, else why the first attempt failed (the supervisor keeps retrying on its own). */
    fun start(s: Settings, onSilent: () -> Unit = {}, onWake: () -> Unit): String? {
        label = try { WakeModels.load(app, s.wakeWord).manifest.wakeWord } catch (_: Exception) { "" }
        return supervisor.start(object : WakeCallbacks {
            override fun onWake() = onWake()
            override fun onSilent() = onSilent()
            override fun onNeedForeground() = bringAppToForeground()
        })
    }

    /** Fully releases the microphone (a session needs it). The supervisor will not restart it until [start]. */
    fun stop() = supervisor.stop("controller")

    /** The UI came back or something looks off: reopen now unless the listener is healthy. */
    fun kick(reason: String) = supervisor.kick(reason)

    /** Diagnostics screen: give the mic away and block until it is released / take it back. */
    fun setPaused(paused: Boolean) = supervisor.setPaused(paused)

    private fun appInForeground(): Boolean = try {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.runningAppProcesses?.any { it.pid == android.os.Process.myPid() && it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND } == true
    } catch (_: Exception) { false }

    /**
     * Android 11 silences the capture of a microphone foreground service that was (re)started from the background
     * (boot, process restart). Re-posting startForeground from a visible activity fixes it, so bring the activity up.
     * Needs "display over other apps"; rate limited by the supervisor.
     */
    private fun bringAppToForeground() {
        if (appInForeground()) { WakeRuntime.log.add("silenced while the app is already in front: not relaunching"); return }
        if (Build.VERSION.SDK_INT >= 23 && !AndroidSettings.canDrawOverlays(app)) {
            WakeRuntime.log.add("silenced, but 'display over other apps' is not granted: cannot open the app by itself"); return
        }
        try {
            app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            WakeRuntime.log.add("opened the app to un-silence the microphone")
        } catch (e: Exception) { Log.w(TAG, "cannot open app: ${e.message}") }
    }
}
