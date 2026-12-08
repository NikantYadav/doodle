package dev.frizz.tablet

import dev.frizz.tablet.net.HubException
import dev.frizz.tablet.net.SessionInfo
import dev.frizz.tablet.net.SessionPrefetcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PrefetchTest {
    private val MIN = 60_000L

    private class Fx(val scope: TestScope, val window: Long = 30 * 60_000L) {
        var fetches = 0
        var fail: Exception? = null
        var fp = "a"
        var enabled = true
        val p = SessionPrefetcher(
            scope.backgroundScope, now = { scope.currentTime },
            fetch = {
                fetches++
                fail?.let { throw it }
                SessionInfo("t$fetches", "wss://x", JsonObject(emptyMap()), emptyMap(), keyId = "k",
                    newSessionExpiresAt = scope.currentTime + window)
            },
            fingerprint = { fp }, enabled = { enabled },
        )
    }

    @Test fun fillsOnStartAndHandsOutOnce() = runTest {
        val f = Fx(this)
        f.p.poke(); runCurrent()
        assertEquals(1, f.fetches)
        val t = f.p.take()
        assertNotNull(t); assertEquals("t1", t!!.info.token)
        assertNull(f.p.take())
        // taking does NOT trigger a refill: no quota wasted until the session ends
        advanceTimeBy(10 * MIN); runCurrent()
        assertEquals(1, f.fetches)
    }

    @Test fun refillsAfterSessionEnds() = runTest {
        val f = Fx(this)
        f.p.poke(); runCurrent(); f.p.take()
        f.p.onSessionEnded(); runCurrent()
        assertEquals(2, f.fetches)
        f.p.onSessionEnded(); runCurrent()         // already cached: no extra fetch
        assertEquals(2, f.fetches)
    }

    @Test fun refillsTwoMinutesBeforeExpiryOnly() = runTest {
        val f = Fx(this)
        f.p.poke(); runCurrent()
        advanceTimeBy(27 * MIN + 59_000); runCurrent()
        assertEquals(1, f.fetches)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(2, f.fetches)
        // and the next one is scheduled again, without any polling in between
        advanceTimeBy(27 * MIN); runCurrent()
        assertEquals(2, f.fetches)
    }

    @Test fun sessionBornInsideItsRefillWindowDoesNotLoop() = runTest {
        val f = Fx(this, window = 90_000L)        // hub with a ~1.5 min window
        f.p.poke(); runCurrent()
        advanceTimeBy(60 * MIN); runCurrent()
        assertEquals(1, f.fetches)
        assertNull(f.p.take())                    // expired by now
    }

    @Test fun expiredSessionIsNeverHandedOut() = runTest {
        val f = Fx(this)
        f.p.poke(); runCurrent()
        f.enabled = false
        advanceTimeBy(31 * MIN); runCurrent()
        assertNull(f.p.take())
    }

    @Test fun backoffOneFiveFifteenThenStays() = runTest {
        val f = Fx(this); f.fail = HubException("down", 0)
        f.p.poke(); runCurrent()
        assertEquals(1, f.fetches)
        advanceTimeBy(59_000); runCurrent(); assertEquals(1, f.fetches)
        advanceTimeBy(2_000); runCurrent(); assertEquals(2, f.fetches)        // after 1 min
        advanceTimeBy(5 * MIN - 3_000); runCurrent(); assertEquals(2, f.fetches)
        advanceTimeBy(2_000); runCurrent(); assertEquals(3, f.fetches)        // after 5 min
        advanceTimeBy(15 * MIN + 1_000); runCurrent(); assertEquals(4, f.fetches)  // after 15 min
        advanceTimeBy(15 * MIN + 1_000); runCurrent(); assertEquals(5, f.fetches)  // stays at 15
        // pokes during back-off never fetch
        f.p.onSessionEnded(); f.p.poke(); runCurrent(); assertEquals(5, f.fetches)
    }

    @Test fun serviceUnavailableHonoursRetryAfterAndRecovers() = runTest {
        val f = Fx(this); f.fail = HubException("busy", 503, 20 * MIN)
        f.p.poke(); runCurrent()
        advanceTimeBy(19 * MIN); runCurrent(); assertEquals(1, f.fetches)
        f.fail = null
        advanceTimeBy(2 * MIN); runCurrent(); assertEquals(2, f.fetches)
        assertTrue(f.p.hasCached); assertEquals(0, f.p.errorCount)
    }

    @Test fun discardDropsAndRefills() = runTest {
        val f = Fx(this)
        f.p.poke(); runCurrent()
        f.p.discard(); runCurrent()
        assertEquals(2, f.fetches)
        assertEquals("t2", f.p.take()!!.info.token)
    }

    @Test fun fingerprintChangeInvalidates() = runTest {
        val f = Fx(this)
        f.p.poke(); runCurrent()
        f.fp = "guest"
        assertNull(f.p.take())
    }

    @Test fun oldHubWithoutExpiryIsNotCached() = runTest {
        var n = 0
        val p = SessionPrefetcher(backgroundScope, { currentTime }, { n++; SessionInfo("t", "w", JsonObject(emptyMap()), emptyMap()) }, { "a" })
        p.poke(); runCurrent()
        assertFalse(p.hasCached); assertNull(p.take())
        // and it must not keep minting sessions against such a hub
        p.onSessionEnded(); p.poke(); advanceTimeBy(60 * 60_000L); runCurrent()
        assertEquals(1, n)
    }
}
