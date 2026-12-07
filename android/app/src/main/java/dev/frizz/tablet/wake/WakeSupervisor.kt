package dev.frizz.tablet.wake

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Callable
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** What the wake word listener is REALLY doing (the UI must never claim LISTENING when it is not). */
enum class WakeState { OFF, STARTING, LISTENING, SILENCED, RETRYING, AFTER_WAKE, PAUSED, FAILED }

data class WakeHealth(
    val state: WakeState = WakeState.OFF,
    val detail: String = "",
    val label: String = "",
    /** How many times the supervisor had to bring a dead listener back (since process start). */
    val restarts: Int = 0,
) {
    val listening get() = state == WakeState.LISTENING
    /** Short text for the status row, empty when all is well. */
    val userMessage: String get() = when (state) {
        WakeState.OFF, WakeState.LISTENING, WakeState.AFTER_WAKE, WakeState.STARTING -> ""
        WakeState.SILENCED -> "Wake word deaf: the microphone delivers silence ($detail). Open the app once."
        WakeState.RETRYING -> "Wake word not listening ($detail), retrying…"
        WakeState.PAUSED -> "Wake word paused ($detail)"
        WakeState.FAILED -> detail
    }
}

/** Why a listener stopped. */
enum class EndReason { WAKE, STOPPED, READ_ERROR, EXCEPTION, STALLED }

/** Snapshot of a running listener as seen by the watchdog; times are on the [WakeExecutor] clock. */
class ListenerStats(val lastFrameAt: Long, val zeroMs: Long, val silenced: Boolean)

/** One open microphone + engine. Implementations MUST release the mic in [stop] (idempotent, may block briefly). */
interface WakeListener {
    fun stats(): ListenerStats
    /** Releases everything. Returns false if the capture thread would not die (resources forcibly released anyway). */
    fun stop(): Boolean
}

/** Delivered by a listener from ITS thread; must never block. [onEnded] is not called after [WakeListener.stop]. */
interface ListenerEvents {
    fun onEnded(reason: EndReason, detail: String)
}

sealed class OpenResult {
    class Ok(val listener: WakeListener) : OpenResult()
    /** [fatal] = retrying cannot help (missing model, missing native lib). */
    class Fail(val message: String, val fatal: Boolean = false) : OpenResult()
}

fun interface WakeListenerFactory { fun open(events: ListenerEvents): OpenResult }

/** Callbacks into the controller. They run on the supervisor thread and must not block. */
interface WakeCallbacks {
    fun onWake()
    /** The microphone delivers only zeros (Android silenced the app); once per episode. */
    fun onSilent() {}
    /** Silenced for a long time: the app probably needs to come to the foreground (rate limited by the supervisor). */
    fun onNeedForeground() {}
}

interface Cancelable { fun cancel() }

/** Single-threaded executor + clock; the supervisor's state is only touched on its thread. */
interface WakeExecutor {
    fun now(): Long
    fun post(r: Runnable)
    fun postDelayed(delayMs: Long, r: Runnable): Cancelable
    /** Runs [f] on the executor thread and waits at most [timeoutMs]; inline when already on it. Null on timeout. */
    fun <T> call(timeoutMs: Long, f: () -> T): T?
}

class ThreadWakeExecutor(name: String = "frizz-wake-sup") : WakeExecutor {
    private val ex = ScheduledThreadPoolExecutor(1) { r -> Thread(r, name).also { it.isDaemon = true } }
        .also { it.removeOnCancelPolicy = true }
    @Volatile private var thread: Thread? = null
    init { ex.execute { thread = Thread.currentThread() } }
    override fun now() = System.nanoTime() / 1_000_000
    override fun post(r: Runnable) { try { ex.execute(r) } catch (_: Exception) {} }
    override fun postDelayed(delayMs: Long, r: Runnable): Cancelable {
        val f = try { ex.schedule(r, delayMs, TimeUnit.MILLISECONDS) } catch (_: Exception) { return object : Cancelable { override fun cancel() {} } }
        return object : Cancelable { override fun cancel() { f.cancel(false) } }
    }
    override fun <T> call(timeoutMs: Long, f: () -> T): T? {
        if (Thread.currentThread() === thread) return f()
        return try { ex.submit(Callable { f() }).get(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
    }
}

/**
 * Owns the lifecycle of the wake listener. The old engine ran one thread that, on any read error or exception, quietly
 * set `running = false` and exited; nothing noticed until the user opened the app, so "Hey Jarvis" worked for a while
 * and then never again. Here every exit of a listener reports a reason, a watchdog checks frames / zero audio /
 * silencing, dead listeners are restarted with exponential backoff, and a wake that no session picks up resumes.
 */
class WakeSupervisor(
    private val exec: WakeExecutor,
    private val factory: WakeListenerFactory,
    private val log: WakeEventLog,
    private val label: () -> String = { "" },
) {
    companion object {
        val BACKOFF_MS = longArrayOf(0, 500, 1_000, 2_000, 4_000, 8_000, 15_000, 30_000)
        const val TICK_MS = 500L
        /** No audio frame for this long while running = the capture thread is wedged. */
        const val STALL_MS = 3_000L
        const val FIRST_FRAME_MS = 5_000L
        const val SILENT_MS = 3_000L
        /** While silenced, tear down and reopen the microphone this often (cheap, may recover a stale capture path). */
        const val SILENT_REOPEN_MS = 20_000L
        const val NEED_FOREGROUND_AFTER_MS = 15_000L
        const val NEED_FOREGROUND_EVERY_MS = 10 * 60_000L
        /** Healthy for this long = the backoff starts again from zero. */
        const val HEALTHY_MS = 10_000L
        /** A wake that no session picks up (session refused to start) re-arms the listener after this. */
        const val RESUME_AFTER_WAKE_MS = 6_000L
        const val CALL_TIMEOUT_MS = 6_000L
    }

    private class Active(val gen: Int, val listener: WakeListener, val openedAt: Long) {
        var gotFrames = false
        var silentReported = false
        var lastReopenAt = 0L
        var silencedSince = 0L
        var healthyReset = false
    }

    private val _health = MutableStateFlow(WakeHealth())
    val health: StateFlow<WakeHealth> = _health.asStateFlow()

    // Everything below is touched only on the executor thread.
    private var desired = false
    private var paused = false
    private var cb: WakeCallbacks? = null
    private var cur: Active? = null
    private var gen = 0
    private var backoffIdx = 0
    private var restarts = 0
    private var lastForegroundAskAt = -1L
    private var retryTask: Cancelable? = null
    private var resumeTask: Cancelable? = null
    private var tickTask: Cancelable? = null

    /** True while the supervisor intends to listen (even if it is currently retrying). */
    @Volatile var isRunning = false
        private set

    /** Starts (or keeps) listening. Returns null if listening, else the reason the first attempt failed (retries go on). */
    fun start(callbacks: WakeCallbacks): String? {
        class Box(val err: String?)
        val r = exec.call(CALL_TIMEOUT_MS) { Box(startOnExec(callbacks)) } ?: return "Wake word start timed out"
        return r.err
    }

    /** Releases the microphone for good (until [start]). Safe from any thread, idempotent. */
    fun stop(reason: String = "stop") { exec.call(CALL_TIMEOUT_MS) { stopOnExec(reason) } }

    /** Something suggests the listener may be dead (UI came back, ...): reopen now unless it is healthy. */
    fun kick(reason: String) { exec.post { kickOnExec(reason) } }

    /** Diagnostics screen: true = give the mic away (blocks until released), false = resume. */
    fun setPaused(p: Boolean) { exec.call(CALL_TIMEOUT_MS) { pauseOnExec(p) } }

    // ---- executor-thread implementation ---------------------------------------------------------

    private fun set(state: WakeState, detail: String = "") {
        _health.value = WakeHealth(state, detail, label(), restarts)
    }

    private fun startOnExec(callbacks: WakeCallbacks): String? {
        cb = callbacks
        if (desired && cur != null && !paused) { return null }   // already listening: same as the old `if (running) return null`
        desired = true; isRunning = true
        backoffIdx = 0
        cancelTimers()
        log.add("START requested")
        return openNow("start")
    }

    private fun stopOnExec(reason: String) {
        val was = desired
        desired = false; isRunning = false
        cancelTimers()
        killCurrent("stop: $reason")
        set(WakeState.OFF)
        if (was) log.add("STOP ($reason)")
    }

    private fun kickOnExec(reason: String) {
        if (!desired || paused) return
        val c = cur
        if (c != null && _health.value.state == WakeState.LISTENING) return
        log.add("KICK ($reason): reopening now")
        cancelTimers()
        killCurrent("kick")
        backoffIdx = 0
        openNow("kick: $reason")
    }

    private fun pauseOnExec(p: Boolean) {
        if (p == paused) return
        paused = p
        if (p) {
            cancelTimers()
            killCurrent("diagnostics screen open")
            set(WakeState.PAUSED, "diagnostics screen open")
            log.add("PAUSED for diagnostics")
        } else {
            log.add("RESUMED after diagnostics")
            if (desired) { backoffIdx = 0; openNow("resume") } else set(WakeState.OFF)
        }
    }

    private fun cancelTimers() {
        retryTask?.cancel(); retryTask = null
        resumeTask?.cancel(); resumeTask = null
        tickTask?.cancel(); tickTask = null
    }

    private fun killCurrent(why: String) {
        val c = cur ?: return
        cur = null
        gen++ // any late event from this listener is ignored
        tickTask?.cancel(); tickTask = null
        val clean = try { c.listener.stop() } catch (e: Throwable) { log.add("listener.stop threw: $e"); false }
        if (!clean) log.add("WARNING listener thread did not die cleanly ($why); mic released forcibly")
    }

    private fun openNow(why: String): String? {
        retryTask = null
        if (!desired) return null
        if (paused) { set(WakeState.PAUSED, "diagnostics screen open"); return null }
        if (cur != null) killCurrent("reopen")
        val myGen = ++gen
        set(WakeState.STARTING)
        val result = try {
            factory.open(object : ListenerEvents {
                override fun onEnded(reason: EndReason, detail: String) { exec.post { ended(myGen, reason, detail) } }
            })
        } catch (e: Throwable) { OpenResult.Fail("listener open threw: $e", fatal = false) }
        return when (result) {
            is OpenResult.Ok -> {
                cur = Active(myGen, result.listener, exec.now())
                log.add("LISTENING opened ($why)")
                scheduleTick()
                null
            }
            is OpenResult.Fail -> {
                log.add("OPEN FAILED ($why): ${result.message}${if (result.fatal) " [fatal, no retry]" else ""}")
                if (result.fatal) { set(WakeState.FAILED, result.message) } else scheduleRetry(result.message)
                result.message
            }
        }
    }

    private fun scheduleRetry(reason: String) {
        if (!desired || paused) return
        val d = BACKOFF_MS[minOf(backoffIdx, BACKOFF_MS.size - 1)]; backoffIdx++
        set(WakeState.RETRYING, reason.take(80))
        log.add("RETRY in ${d} ms (attempt $backoffIdx): $reason")
        retryTask?.cancel()
        retryTask = exec.postDelayed(d) { openNow("retry") }
    }

    private fun ended(g: Int, reason: EndReason, detail: String) {
        val c = cur
        if (c == null || c.gen != g) { return }       // stale: we already killed/replaced it
        cur = null; gen++
        tickTask?.cancel(); tickTask = null
        try { c.listener.stop() } catch (_: Throwable) {}
        val ranMs = exec.now() - c.openedAt
        when (reason) {
            EndReason.WAKE -> {
                log.add("WAKE detected after ${ranMs} ms; mic released for the session")
                set(WakeState.AFTER_WAKE)
                resumeTask?.cancel()
                resumeTask = exec.postDelayed(RESUME_AFTER_WAKE_MS) {
                    resumeTask = null
                    if (desired && cur == null) { log.add("no session took over after a wake: re-arming"); backoffIdx = 0; openNow("rearm after wake") }
                }
                try { cb?.onWake() } catch (e: Throwable) { log.add("onWake callback threw: $e") }
            }
            EndReason.STOPPED -> {}
            else -> {
                restarts++
                log.add("LISTENER DIED: $reason $detail (after ${ranMs} ms)")
                if (c.healthyReset || (c.gotFrames && ranMs >= HEALTHY_MS)) backoffIdx = 0
                scheduleRetry("$reason $detail".trim())
            }
        }
    }

    private fun scheduleTick() {
        tickTask?.cancel()
        tickTask = exec.postDelayed(TICK_MS) { tick() }
    }

    private fun tick() {
        tickTask = null
        val c = cur ?: return
        if (!desired || paused) return
        val now = exec.now()
        val st = try { c.listener.stats() } catch (e: Throwable) { null }
        if (st == null) { scheduleTick(); return }
        val hasFrame = st.lastFrameAt >= c.openedAt && st.lastFrameAt != 0L
        if (hasFrame) c.gotFrames = true
        val idleFor = now - (if (hasFrame) st.lastFrameAt else c.openedAt)
        if (idleFor > (if (hasFrame) STALL_MS else FIRST_FRAME_MS)) {
            restarts++
            log.add("WATCHDOG: no audio frame for ${idleFor} ms: capture thread wedged, restarting")
            killCurrent("stalled")
            scheduleRetry("no audio frames for ${idleFor / 1000} s")
            return
        }
        val deaf = st.silenced || st.zeroMs >= SILENT_MS
        if (deaf) {
            val why = if (st.silenced) "Android silenced this app's capture" else "all-zero audio for ${st.zeroMs / 1000} s"
            if (c.silencedSince == 0L) { c.silencedSince = now; c.lastReopenAt = now; log.add("SILENCED: $why") }
            if (_health.value.state != WakeState.SILENCED) set(WakeState.SILENCED, why)
            if (!c.silentReported) { c.silentReported = true; try { cb?.onSilent() } catch (_: Throwable) {} }
            if (now - c.silencedSince >= NEED_FOREGROUND_AFTER_MS && (lastForegroundAskAt < 0 || now - lastForegroundAskAt >= NEED_FOREGROUND_EVERY_MS)) {
                lastForegroundAskAt = now
                log.add("SILENCED for ${(now - c.silencedSince) / 1000} s: asking for the app to come to the foreground")
                try { cb?.onNeedForeground() } catch (_: Throwable) {}
            }
            if (now - c.lastReopenAt >= SILENT_REOPEN_MS) {
                restarts++
                log.add("SILENCED: reopening the microphone")
                killCurrent("silenced reopen")
                openNow("silenced reopen")
                return
            }
        } else if (hasFrame) {
            if (c.silencedSince != 0L) { log.add("audio is back after ${(now - c.silencedSince) / 1000} s of silence"); c.silencedSince = 0L; c.silentReported = false }
            if (_health.value.state != WakeState.LISTENING) {
                set(WakeState.LISTENING)
                if (c.silencedSince == 0L && now - c.openedAt < 5_000) log.add("LISTENING confirmed (first audio frame)")
            }
            if (!c.healthyReset && now - c.openedAt >= HEALTHY_MS) { c.healthyReset = true; backoffIdx = 0 }
        }
        scheduleTick()
    }
}
