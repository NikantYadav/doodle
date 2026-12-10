package dev.frizz.tablet

import dev.frizz.tablet.net.HubParsing
import dev.frizz.tablet.net.ToolResult
import dev.frizz.tablet.tools.PlayerWake
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerWakeTest {
    private val closed = ToolResult(error = "no player", code = PlayerWake.NO_PLAYER)
    private val fine = ToolResult()
    private var starts = 0
    private var calls = 0

    private fun wake(canStart: Boolean = true) = PlayerWake(start = { yield(); starts++; canStart }, pause = { yield() })

    /** A hub that has no player for the first [fails] calls. */
    private fun hub(fails: Int): suspend () -> ToolResult = { if (calls++ < fails) closed else fine }

    @Test fun startsSpotifyAndAsksAgain() = runBlocking {
        assertEquals(fine, wake().call("play", null, hub(2)))
        assertEquals(1, starts)
        assertEquals(3, calls)
    }

    @Test fun leavesWorkingAndSilentRequestsAlone() = runBlocking {
        assertEquals(fine, wake().call("play", null, hub(0)))
        calls = 0
        assertEquals(closed, wake().call("pause", null, hub(9)))
        assertEquals(0, starts)
        assertEquals(1, calls)
    }

    @Test fun givesUpWhenThePlayerNeverShowsUp() = runBlocking {
        assertEquals(closed, wake().call("resume", null, hub(99)))
        assertEquals(1 + PlayerWake.WAITS_MS.size, calls)
    }

    @Test fun keepsTheErrorWhenSpotifyCannotBeStarted() = runBlocking {
        assertEquals(closed, wake(canStart = false).call("play", null, hub(99)))
        assertEquals(1, calls)
    }

    @Test fun twoCallsOfOneSentenceStartItOnce() = runBlocking {
        val w = wake()
        var up = 0
        val request: suspend () -> ToolResult = { yield(); if (up++ < 2) closed else fine }
        val results = listOf(async { w.call("play", null, request) }, async { w.call("next", null, request) }).awaitAll()
        assertEquals(listOf(fine, fine), results)
        assertEquals(1, starts)
    }

    @Test fun readsTheCodeFromTheHubReply() {
        assertEquals(PlayerWake.NO_PLAYER, HubParsing.parseToolResult("""{"error":"x","code":"spotify_no_device"}""").code)
        assertEquals(null, HubParsing.parseToolResult("""{"error":"x"}""").code)
    }
}
