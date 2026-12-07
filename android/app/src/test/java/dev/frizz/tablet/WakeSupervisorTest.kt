package dev.frizz.tablet

import dev.frizz.tablet.wake.Cancelable
import dev.frizz.tablet.wake.EndReason
import dev.frizz.tablet.wake.ListenerEvents
import dev.frizz.tablet.wake.ListenerStats
import dev.frizz.tablet.wake.OpenResult
import dev.frizz.tablet.wake.WakeCallbacks
import dev.frizz.tablet.wake.WakeEventLog
import dev.frizz.tablet.wake.WakeExecutor
import dev.frizz.tablet.wake.WakeListener
import dev.frizz.tablet.wake.WakeListenerFactory
import dev.frizz.tablet.wake.WakeState
import dev.frizz.tablet.wake.WakeSupervisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue
import kotlin.random.Random

/** Deterministic virtual-time executor: every task runs on the test thread, in time order. */
private class ManualExecutor : WakeExecutor {
    private class T(val at: Long, val seq: Long, val r: Runnable) { var dead = false }
    private val q = PriorityQueue<T>(compareBy<T>({ it.at }, { it.seq }))
    private var seq = 0L
    var time = 0L
    /** Called every [STEP] ms of virtual time (fake audio frames). */
    var onStep: (Long) -> Unit = {}
    override fun now() = time
    override fun post(r: Runnable) { q.add(T(time, seq++, r)) }
    override fun postDelayed(delayMs: Long, r: Runnable): Cancelable { val t = T(time + delayMs, seq++, r); q.add(t); return object : Cancelable { override fun cancel() { t.dead = true } } }
    override fun <T> call(timeoutMs: Long, f: () -> T): T? = f()
    fun advance(ms: Long) {
        val end = time + ms
        while (true) {
            drainDue()
            if (time >= end) break
            time = minOf(end, time + STEP); onStep(time)
        }
        drainDue()
    }
    fun runPending() = drainDue()
    private fun drainDue() { while (true) { val t = q.peek() ?: return; if (t.at > time) return; q.poll(); if (!t.dead) t.r.run() } }
    companion object { const val STEP = 40L }
}

private class FakeListener(val ex: ManualExecutor, val events: ListenerEvents, val f: FakeFactory) : WakeListener {
    var alive = true
    var emitFrames = true
    var silentAudio = false
    var silencedFlag = false
    var lastFrame = 0L
    var zeroMs = 0L
    var stopClean = true
    override fun stats() = ListenerStats(lastFrame, zeroMs, silencedFlag)
    override fun stop(): Boolean { if (alive) { alive = false; f.openNow-- }; return stopClean }
    fun step(now: Long) {
        if (!alive || !emitFrames) return
        lastFrame = now
        if (silentAudio) zeroMs += ex.let { ManualExecutor.STEP } else zeroMs = 0
    }
    fun die(r: EndReason, d: String = "") { if (alive) { alive = false; f.openNow--; events.onEnded(r, d) } }
}

private class FakeFactory(val ex: ManualExecutor) : WakeListenerFactory {
    val listeners = ArrayList<FakeListener>()
    var openNow = 0
    var maxConcurrent = 0
    var opens = 0
    var failNext = 0
    var failFatal = false
    var onOpen: (FakeListener) -> Unit = {}
    val current get() = listeners.lastOrNull { it.alive }
    override fun open(events: ListenerEvents): OpenResult {
        opens++
        if (failNext > 0) { failNext--; return OpenResult.Fail(if (failFatal) "model missing" else "Mic unavailable (busy)", failFatal) }
        val l = FakeListener(ex, events, this); listeners += l; openNow++; maxConcurrent = maxOf(maxConcurrent, openNow); onOpen(l)
        return OpenResult.Ok(l)
    }
}

private class Cb : WakeCallbacks {
    var wakes = 0; var silent = 0; var foreground = 0
    override fun onWake() { wakes++ }
    override fun onSilent() { silent++ }
    override fun onNeedForeground() { foreground++ }
}

class WakeSupervisorTest {
    private val ex = ManualExecutor()
    private val fac = FakeFactory(ex)
    private val log = WakeEventLog()
    private val sup = WakeSupervisor(ex, fac, log) { "Hey Jarvis" }
    private val cb = Cb()

    init { ex.onStep = { t -> fac.listeners.forEach { it.step(t) } } }

    private val state get() = sup.health.value.state

    @Test fun listeningOnlyAfterFirstFrame() {
        assertNull(sup.start(cb))
        assertEquals(WakeState.STARTING, state)       // opened, but no audio proven yet: must NOT claim to be listening
        ex.advance(1000)
        assertEquals(WakeState.LISTENING, state)
        assertTrue(sup.isRunning)
        assertEquals("", sup.health.value.userMessage)
    }

    @Test fun startTwiceKeepsOneListener() {
        sup.start(cb); ex.advance(1000); sup.start(cb); sup.start(cb); ex.advance(1000)
        assertEquals(1, fac.opens); assertEquals(1, fac.maxConcurrent)
    }

    @Test fun readErrorIsDetectedAndRestarted() {
        sup.start(cb); ex.advance(2000)
        fac.current!!.die(EndReason.READ_ERROR, "AudioRecord.read returned -6")   // ERROR_DEAD_OBJECT
        ex.runPending()
        assertTrue(state == WakeState.RETRYING || state == WakeState.STARTING)
        ex.advance(2000)
        assertEquals(WakeState.LISTENING, state)
        assertEquals(2, fac.opens); assertEquals(1, sup.health.value.restarts)
        assertTrue(log.snapshot().any { it.contains("LISTENER DIED: READ_ERROR") })
    }

    @Test fun exceptionIsDetectedAndRestarted() {
        sup.start(cb); ex.advance(2000)
        fac.current!!.die(EndReason.EXCEPTION, "java.lang.IllegalStateException")
        ex.advance(2000)
        assertEquals(WakeState.LISTENING, state); assertEquals(2, fac.opens)
    }

    @Test fun backoffGrowsWhileOpeningKeepsFailingAndResetsAfterHealthy() {
        sup.start(cb); ex.advance(2000)
        fac.failNext = 4
        fac.current!!.die(EndReason.READ_ERROR)
        val t0 = ex.time
        ex.runPending()
        // attempts after 0, 0.5, 1, 2 s of backoff fail, the 5th (after 4 s) succeeds => 7.5 s
        ex.advance(7_400); assertTrue(state == WakeState.RETRYING)
        assertTrue(sup.health.value.userMessage.contains("retrying"))
        ex.advance(1_000); assertEquals(WakeState.LISTENING, state)
        assertTrue(ex.time - t0 in 7_400..8_600)
        // healthy for > 10 s: the next death restarts immediately again
        ex.advance(11_000)
        fac.current!!.die(EndReason.READ_ERROR); ex.runPending(); ex.advance(700)
        assertEquals(WakeState.LISTENING, state)
    }

    @Test fun mouthOpenFailureAfterSessionKeepsRetryingForever() {
        // "start() failing after a session because the mic is not free yet" - used to be dead until the UI reopened.
        fac.failNext = 12
        assertNotNull(sup.start(cb))
        ex.advance(5 * 60_000)
        assertEquals(WakeState.LISTENING, state)
        assertTrue(fac.opens >= 13)
    }

    @Test fun fatalErrorIsNotRetriedAndIsShown() {
        fac.failNext = 1; fac.failFatal = true
        assertNotNull(sup.start(cb)); ex.advance(120_000)
        assertEquals(1, fac.opens); assertEquals(WakeState.FAILED, state)
        assertEquals("model missing", sup.health.value.userMessage)
        // a later explicit start tries again
        fac.failFatal = false; assertNull(sup.start(cb)); ex.advance(1000); assertEquals(WakeState.LISTENING, state)
    }

    @Test fun watchdogRestartsWedgedCaptureThread() {
        sup.start(cb); ex.advance(3000)
        fac.current!!.emitFrames = false     // read() blocks forever
        ex.advance(WakeSupervisor.STALL_MS + 2_000)
        assertTrue(log.snapshot().any { it.contains("WATCHDOG") })
        ex.advance(3_000); assertEquals(WakeState.LISTENING, state); assertEquals(2, fac.opens)
        assertFalse(fac.listeners[0].alive)
    }

    @Test fun watchdogRestartsListenerThatNeverDeliversAFrame() {
        fac.onOpen = { if (fac.opens == 1) it.emitFrames = false }
        sup.start(cb)
        ex.advance(WakeSupervisor.FIRST_FRAME_MS + 4_000)
        assertEquals(WakeState.LISTENING, state); assertEquals(2, fac.opens)
    }

    @Test fun allZeroAudioIsReportedAsSilencedNotListening() {
        sup.start(cb); ex.advance(2000)
        fac.current!!.silentAudio = true
        ex.advance(WakeSupervisor.SILENT_MS + 1_000)
        assertEquals(WakeState.SILENCED, state)
        assertEquals(1, cb.silent)
        assertTrue(sup.health.value.userMessage.contains("silence"))
        assertFalse(sup.health.value.listening)
    }

    @Test fun silencedAppAsksToComeToForegroundOnceAndReopensPeriodically() {
        sup.start(cb); ex.advance(2000)
        fac.onOpen = { it.silentAudio = true }
        fac.current!!.silentAudio = true
        ex.advance(5 * 60_000)
        assertEquals(WakeState.SILENCED, state)
        assertEquals(1, cb.foreground)                           // rate limited (10 min)
        assertTrue("reopened ${fac.opens}", fac.opens >= 10)    // every 20 s
        assertEquals(1, fac.maxConcurrent)
        // user opens the app: the new capture delivers audio and the listener is honest again
        fac.onOpen = {}; sup.kick("ui")
        ex.advance(1500); assertEquals(WakeState.LISTENING, state)
    }

    @Test fun isClientSilencedFlagCountsAsSilenced() {
        sup.start(cb); ex.advance(2000)
        fac.current!!.silencedFlag = true
        ex.advance(WakeSupervisor.TICK_MS * 3); assertEquals(WakeState.SILENCED, state)
        fac.current!!.silencedFlag = false
        ex.advance(WakeSupervisor.TICK_MS * 3); assertEquals(WakeState.LISTENING, state)
    }

    @Test fun wakeReleasesListenerAndStaysQuietWhenControllerStopsIt() {
        sup.start(cb); ex.advance(2000)
        fac.current!!.die(EndReason.WAKE); ex.runPending()
        assertEquals(1, cb.wakes); assertEquals(WakeState.AFTER_WAKE, state); assertEquals(0, fac.openNow)
        sup.stop("session")                                         // what beginSession does
        ex.advance(60_000)
        assertEquals(1, fac.opens); assertEquals(WakeState.OFF, state); assertFalse(sup.isRunning)
    }

    @Test fun wakeWithoutSessionRearmsByItself() {
        sup.start(cb); ex.advance(2000)
        fac.current!!.die(EndReason.WAKE); ex.runPending()
        ex.advance(WakeSupervisor.RESUME_AFTER_WAKE_MS + 2_000)
        assertEquals(WakeState.LISTENING, state); assertEquals(2, fac.opens)
    }

    @Test fun stopCancelsPendingRetryAndIsIdempotent() {
        sup.start(cb); ex.advance(2000); fac.failNext = 100
        fac.current!!.die(EndReason.READ_ERROR); ex.advance(3_000)
        assertEquals(WakeState.RETRYING, state)
        sup.stop(); sup.stop(); val opens = fac.opens
        ex.advance(5 * 60_000); assertEquals(opens, fac.opens); assertEquals(WakeState.OFF, state)
    }

    @Test fun lateEventOfAKilledListenerIsIgnored() {
        sup.start(cb); ex.advance(2000)
        val old = fac.current!!
        sup.stop(); sup.start(cb); ex.advance(1500)
        old.alive = true; old.die(EndReason.READ_ERROR)            // stale thread reports after being replaced
        ex.advance(2000)
        assertEquals(WakeState.LISTENING, state); assertEquals(2, fac.opens)
    }

    @Test fun uncleanListenerStopIsLoggedAndStillRestarts() {
        sup.start(cb); ex.advance(2000)
        fac.current!!.stopClean = false; fac.current!!.emitFrames = false
        ex.advance(10_000)
        assertTrue(log.snapshot().any { it.contains("did not die cleanly") })
        assertEquals(WakeState.LISTENING, state)
    }

    @Test fun pauseGivesTheMicAwayAndResumeTakesItBack() {
        sup.start(cb); ex.advance(2000)
        sup.setPaused(true)
        assertEquals(0, fac.openNow); assertEquals(WakeState.PAUSED, state)
        ex.advance(60_000); assertEquals(1, fac.opens)
        sup.setPaused(false); ex.advance(1500)
        assertEquals(WakeState.LISTENING, state); assertEquals(1, fac.openNow)
    }

    @Test fun kickReopensADeadListenerButLeavesAHealthyOneAlone() {
        sup.start(cb); ex.advance(2000); sup.kick("ui"); ex.advance(500); assertEquals(1, fac.opens)
        fac.failNext = 6; fac.current!!.die(EndReason.READ_ERROR); ex.advance(1_000)   // now in a long backoff
        assertEquals(WakeState.RETRYING, state)
        fac.failNext = 0; sup.kick("ui"); ex.advance(1_500)
        assertEquals(WakeState.LISTENING, state)
    }

    /** 160 wake -> session -> re-arm cycles, a third of them with failures; exactly like AssistantController drives it. */
    @Test fun hundredsOfSessionCyclesAlwaysEndListening() {
        val rnd = Random(7)
        sup.start(cb); ex.advance(1500)
        for (i in 1..160) {
            assertEquals("cycle $i before wake", WakeState.LISTENING, state)
            ex.advance(rnd.nextLong(100, 20_000))
            fac.current!!.die(EndReason.WAKE); ex.runPending()
            assertEquals(i, cb.wakes)
            when (rnd.nextInt(6)) {
                0 -> { /* wake but the controller never starts a session (not configured): supervisor re-arms itself */
                    ex.advance(WakeSupervisor.RESUME_AFTER_WAKE_MS + 3_000)
                    continue
                }
                else -> {
                    sup.stop("session")                       // session job: wake.stop()
                    assertEquals(0, fac.openNow)
                    ex.advance(rnd.nextLong(500, 90_000))      // the session
                    if (rnd.nextInt(3) == 0) fac.failNext = rnd.nextInt(1, 5)   // mic not free yet after the session
                    if (rnd.nextInt(5) == 0) { sup.start(cb); fac.current?.let { if (rnd.nextBoolean()) it.die(EndReason.READ_ERROR) } }
                    else sup.start(cb)
                    ex.advance(60_000)
                }
            }
        }
        ex.advance(60_000)
        assertEquals(WakeState.LISTENING, state)
        assertEquals(1, fac.maxConcurrent)
        assertEquals(1, fac.openNow)
    }

    @Test fun eventLogRingBufferKeepsNewestLines() {
        val l = WakeEventLog(maxLines = 5)
        for (i in 1..20) l.add("e$i")
        val s = l.snapshot(); assertEquals(5, s.size); assertTrue(s.last().endsWith("e20")); assertTrue(s.first().endsWith("e16"))
    }
}
