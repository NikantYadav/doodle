package dev.frizz.tablet

import dev.frizz.tablet.live.AudioGate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveBufferTest {
    private fun chunk(v: Int, n: Int = 3200) = ByteArray(n) { v.toByte() }
    private fun firsts(l: List<ByteArray>) = l.map { it[0].toInt() }

    @Test fun buffersThenFlushesInOrderThenForwardsLive() {
        val g = AudioGate()
        val sent = mutableListOf<ByteArray>()
        for (i in 1..5) g.offer(chunk(i), 3200)
        g.attach { b, l -> sent += b.copyOf(l); true }
        assertEquals(listOf(1, 2, 3, 4, 5), firsts(sent))
        g.offer(chunk(6), 3200)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), firsts(sent))
        assertEquals(0, g.bufferedBytes)
    }

    @Test fun capIsTenSecondsAndDropsOldest() {
        val g = AudioGate()
        for (i in 1..120) g.offer(chunk(i % 100 + 1), 3200)      // 12 s
        assertEquals(320_000, g.bufferedBytes)
        val sent = mutableListOf<ByteArray>()
        g.attach { b, l -> sent += b.copyOf(l); true }
        assertEquals(100, sent.size)
        assertEquals(21 % 100 + 1, sent.first()[0].toInt())        // chunks 1..20 were dropped
    }

    @Test fun callerMayReuseItsBuffer() {
        val g = AudioGate(); val buf = ByteArray(4)
        buf.fill(7); g.offer(buf, 4); buf.fill(9); g.offer(buf, 4)
        val sent = mutableListOf<ByteArray>()
        g.attach { b, l -> sent += b.copyOf(l); true }
        assertEquals(listOf(7, 9), firsts(sent))
    }

    @Test fun congestedSenderKeepsChunksAndPreservesOrder() {
        val g = AudioGate(); var open = false
        val sent = mutableListOf<ByteArray>()
        g.offer(chunk(1), 100); g.offer(chunk(2), 100)
        g.attach { b, l -> if (open) { sent += b.copyOf(l); true } else false }
        g.offer(chunk(3), 100)
        assertTrue(sent.isEmpty()); assertEquals(300, g.bufferedBytes)
        open = true
        g.offer(chunk(4), 100)
        assertEquals(listOf(1, 2, 3, 4), firsts(sent))
    }

    @Test fun reconnectBeforeAnyAnswerReplaysWithoutDuplicates() {
        val g = AudioGate()
        val s1 = mutableListOf<ByteArray>(); val s2 = mutableListOf<ByteArray>()
        g.offer(chunk(1), 100); g.offer(chunk(2), 100)
        g.attach { b, l -> s1 += b.copyOf(l); true }
        g.offer(chunk(3), 100)
        g.detach()                                   // socket died before the server answered
        g.offer(chunk(4), 100)                       // speech continues while reconnecting
        g.attach { b, l -> s2 += b.copyOf(l); true }
        assertEquals(listOf(1, 2, 3), firsts(s1))
        assertEquals(listOf(1, 2, 3, 4), firsts(s2))  // new session gets everything exactly once, in order
    }

    @Test fun afterServerAnsweredNothingIsReplayed() {
        val g = AudioGate()
        val s1 = mutableListOf<ByteArray>(); val s2 = mutableListOf<ByteArray>()
        g.attach { b, l -> s1 += b.copyOf(l); true }
        g.offer(chunk(1), 100)
        g.serverContent()
        g.offer(chunk(2), 100)
        g.detach(); g.offer(chunk(3), 100)
        g.attach { b, l -> s2 += b.copyOf(l); true }
        assertEquals(listOf(3), firsts(s2))
    }

    @Test fun chimeWindowIsSilencedNotDropped() {
        var t = 0L
        val g = AudioGate(clock = { t })
        g.mask(400)
        g.offer(chunk(5, 10), 10)
        t = 450
        g.offer(chunk(6, 10), 10)
        val sent = mutableListOf<ByteArray>()
        g.attach { b, l -> sent += b.copyOf(l); true }
        assertEquals(2, sent.size)
        assertArrayEquals(ByteArray(10), sent[0])
        assertEquals(6, sent[1][0].toInt())
    }
}
