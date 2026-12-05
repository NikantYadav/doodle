package dev.frizz.tablet

import dev.frizz.tablet.tools.AppMatcher
import dev.frizz.tablet.tools.ToolDispatcher
import dev.frizz.tablet.tools.ToolOutcome
import dev.frizz.tablet.tools.ToolRouter
import dev.frizz.tablet.tools.ToolTarget
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRoutingTest {
    private val targets = mapOf("play_music" to "hub", "set_timer" to "device", "weird_device" to "device")

    @Test fun routesByTargetsMap() {
        assertEquals(ToolTarget.HUB, ToolRouter.targetFor("play_music", targets))
        assertEquals(ToolTarget.DEVICE, ToolRouter.targetFor("set_timer", targets))
        assertEquals(ToolTarget.DEVICE, ToolRouter.targetFor("weird_device", targets))
    }

    @Test fun fallsBackToKnownDeviceToolsThenHub() {
        assertEquals(ToolTarget.DEVICE, ToolRouter.targetFor("set_volume", emptyMap()))
        assertEquals(ToolTarget.DEVICE, ToolRouter.targetFor("get_device_status", emptyMap()))
        assertEquals(ToolTarget.HUB, ToolRouter.targetFor("get_weather", emptyMap()))
    }

    @Test fun hubDeclarationOverridesFallback() {
        assertEquals(ToolTarget.HUB, ToolRouter.targetFor("set_timer", mapOf("set_timer" to "hub")))
    }

    private fun dispatcher(log: MutableList<String>) = ToolDispatcher(
        { targets },
        { n, _ -> log += "device:$n"; ToolOutcome(buildJsonObject { put("ok", true) }) },
        { n, _ -> log += "hub:$n"; ToolOutcome(buildJsonObject { put("ok", true) }) },
    )

    @Test fun dispatchCallsCorrectExecutor() = runBlocking {
        val log = mutableListOf<String>()
        val d = dispatcher(log)
        d.dispatch("set_timer", JsonObject(emptyMap()))
        d.dispatch("play_music", JsonObject(emptyMap()))
        d.dispatch("unknown_tool", JsonObject(emptyMap()))
        assertEquals(listOf("device:set_timer", "hub:play_music", "hub:unknown_tool"), log)
    }

    @Test fun executorExceptionBecomesErrorResponse() = runBlocking {
        val d = ToolDispatcher({ targets }, { _, _ -> error("kaput") }, { _, _ -> error("x") })
        val out = d.dispatch("set_timer", JsonObject(emptyMap()))
        assertEquals("false", out.response["ok"]!!.jsonPrimitive.content)
        assertEquals("kaput", out.response["error"]!!.jsonPrimitive.content)
    }

    @Test fun fuzzyAppMatching() {
        val apps = listOf(
            AppMatcher.Candidate("Spotify", "com.spotify.music"),
            AppMatcher.Candidate("YouTube", "com.google.android.youtube"),
            AppMatcher.Candidate("YouTube Music", "com.google.android.apps.youtube.music"),
            AppMatcher.Candidate("Samsung Internet", "com.sec.android.app.sbrowser"),
            AppMatcher.Candidate("Clock", "com.sec.android.app.clockpackage"),
        )
        assertEquals("com.spotify.music", AppMatcher.bestMatch("spotify", apps)!!.packageName)
        assertEquals("com.google.android.youtube", AppMatcher.bestMatch("youtube", apps)!!.packageName)
        assertEquals("com.google.android.apps.youtube.music", AppMatcher.bestMatch("youtube music", apps)!!.packageName)
        assertEquals("com.sec.android.app.sbrowser", AppMatcher.bestMatch("internet", apps)!!.packageName)
        assertEquals("com.spotify.music", AppMatcher.bestMatch("spotfy", apps)!!.packageName)
        assertNull(AppMatcher.bestMatch("zzzzqqq", apps))
        assertTrue(AppMatcher.score("clock", "Clock") > AppMatcher.score("clock", "Samsung Internet"))
        assertFalse(AppMatcher.score("", "Clock") > 0)
    }
}
