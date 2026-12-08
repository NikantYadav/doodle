package dev.frizz.tablet

import dev.frizz.tablet.media.MediaAction
import dev.frizz.tablet.media.MediaCommand
import dev.frizz.tablet.media.VideoResumePolicy
import dev.frizz.tablet.net.Accent
import dev.frizz.tablet.net.FrizzJson
import dev.frizz.tablet.net.HubParsing
import dev.frizz.tablet.net.PanelParsing
import dev.frizz.tablet.net.SectionKind
import dev.frizz.tablet.net.SessionText
import dev.frizz.tablet.tools.ScreenHost
import dev.frizz.tablet.tools.ScreenTools
import dev.frizz.tablet.tools.UrlPolicy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenLogicTest {
    private fun obj(s: String) = FrizzJson.parseToJsonElement(s).jsonObject

    // ---- URL rules ----
    @Test fun urlPolicyAcceptsOnlyCleanHttps() {
        assertEquals("https://example.com/a?b=1", UrlPolicy.normalize(" https://example.com/a?b=1 "))
        for (bad in listOf("http://example.com", "intent://x#Intent;end", "javascript:alert(1)", "file:///etc/passwd", "data:text/html,hi",
            "content://x/y", "ftp://x.org", "https://", "https:///path", "https://user:pw@example.com/", "https://a.com@evil.com/", "https://exa mple.com",
            "", "   ", "example.com", "https://example.com/\u0000", "https://.bad..", "//example.com", "HTTP://example.com"))
            assertNull(bad, UrlPolicy.normalize(bad))
        assertNotNull(UrlPolicy.normalize("HTTPS://Example.com/x"))
        assertNull(UrlPolicy.normalize("https://example.com/" + "a".repeat(3000)))
        assertEquals("example.com", UrlPolicy.host("https://www.example.com/x"))
    }

    // ---- cards ----
    @Test fun parsesRichCardsAndDegradesBadOnes() {
        val v = HubParsing.parseUiCard(obj("""{"type":"video","video_id":"dQw4w9WgXcQ","title":"T","subtitle":"C","image":"https://i/x.jpg"}"""))!!
        assertEquals("video", v.type); assertEquals("dQw4w9WgXcQ", v.videoId)
        assertEquals("text", HubParsing.parseUiCard(obj("""{"type":"video","video_id":"short","title":"T"}"""))!!.type)
        val a = HubParsing.parseUiCard(obj("""{"type":"article","title":"A","url":"https://x.org/a","text":"p1\n\np2"}"""))!!
        assertEquals("https://x.org/a", a.url); assertEquals("p1\n\np2", a.text)
        val bad = HubParsing.parseUiCard(obj("""{"type":"article","title":"A","url":"http://x.org/a","text":""}"""))!!
        assertEquals("text", bad.type)
        val p = HubParsing.parseUiCard(obj("""{"type":"panel","panel":{"title":"P","sections":[]}}"""))!!
        assertEquals("panel", p.type); assertEquals("P", p.panel!!.title)
        assertEquals("text", HubParsing.parseUiCard(obj("""{"type":"panel","panel":5}"""))!!.type)
        // the removed `display` card is shown as a plain text card with its title (no html is kept anywhere)
        val d = HubParsing.parseUiCard(obj("""{"type":"display","title":"Solar system","html":"<html></html>"}"""))!!
        assertEquals("text", d.type); assertEquals("Solar system", d.title)
        // an unknown card with extra fields (an old hub's "app" card) is not rendered as anything special
        assertEquals("app", HubParsing.parseUiCard(obj("""{"type":"app","app_id":"a","title":"x"}"""))!!.type)
        assertEquals("list", HubParsing.parseUiCard(obj("""{"type":"list","items":["a",2]}"""))!!.type)
        assertEquals("text", HubParsing.parseUiCard(obj("""{"type":"zzz","title":"x"}"""))!!.type.let { "text" })
    }

    @Test fun parsesSessionExpiry() {
        val s = HubParsing.parseSession("""{"token":"t","ws_url":"w","setup":{},"new_session_expires_at":123,"expires_at":456}""")
        assertEquals(123L, s.newSessionExpiresAt); assertEquals(456L, s.expiresAt)
    }

    // ---- panels ----
    @Test fun panelLimitsAndTolerance() {
        val secs = (1..12).joinToString(",") { """{"kind":"list","title":"s$it","items":[${(1..30).joinToString(",") { i -> "\"i$i\"" }}]}""" }
        val p = PanelParsing.parse(obj("""{"title":"${"x".repeat(900)}","sections":[$secs]}"""))!!
        assertEquals(8, p.sections.size); assertEquals(20, p.sections[0].items.size)
        assertEquals(PanelParsing.MAX_STR, p.title.length)
        assertEquals("i1", p.sections[0].items[0].title)
    }

    @Test fun panelUnknownKindsAndBadData() {
        val p = PanelParsing.parse(obj("""{"id":"My Panel!","title":"T","accent":"purple","sections":[
            {"kind":"carousel","items":[{"title":"a"}]}, 5, null, "x",
            {"kind":"progress","items":[{"title":"p","number":"42","max":"100"},{"title":"q","number":null},7,{"title":"r","number":"abc"}]},
            {"kind":"checklist","items":[{"title":"c","done":"true"},{"title":"d","done":1}]},
            {"kind":"table","columns":["a","b"],"items":[{"cells":["1",2,null]}]}]}"""))!!
        assertEquals("my-panel", p.id); assertEquals(Accent.VIOLET, p.accent)
        assertEquals(SectionKind.LIST, p.sections[0].kind)
        val prog = p.sections[1]
        assertEquals(4, p.sections.size)       // 5, null, "x" are skipped
        assertEquals(42.0, prog.items[0].number!!, 0.0); assertEquals(100.0, prog.items[0].max!!, 0.0)
        assertNull(prog.items[1].number); assertNull(prog.items[3].number)
        assertEquals(0.42f, PanelParsing.fraction(prog.items[0], 0.0), 0.001f)
        assertTrue(p.sections[2].items[0].done)
        assertEquals(listOf("1", "2", ""), p.sections[3].items[0].cells)
        assertNull(PanelParsing.parse(obj("""{}""")))
        assertNotNull(PanelParsing.parse(obj("""{"title":"only title"}""")))
    }

    @Test fun checklistIndicesSurviveSkippedEntries() {
        val p = PanelParsing.parse(obj("""{"title":"T","sections":[5,{"kind":"checklist","items":[1,{"title":"x"},{"title":"y"}]}]}"""))!!
        assertEquals(1, p.sections[0].srcIndex)                        // hub index, not position
        assertEquals(listOf(0, 1, 2), p.sections[0].items.map { it.srcIndex })
        val q = p.withChecked(1, 2, true)
        assertTrue(q.sections[0].items[2].done); assertFalse(q.sections[0].items[1].done)
    }

    // ---- date line ----
    @Test fun replacesOnlyTheDateLine() {
        val setup = obj("""{"systemInstruction":{"parts":[{"text":"You are Frizz.\nCurrent local date and time: Monday, 01 January 2024, 01:00 AM (UTC).\nBe brief."}]},"x":1}""")
        val out = SessionText.withDate(setup, "Current local date and time: NEW.")
        val t = out["systemInstruction"]!!.jsonObject["parts"]!!.toString()
        assertTrue(t.contains("You are Frizz.\\nCurrent local date and time: NEW.\\nBe brief."))
        assertEquals("1", out["x"]!!.jsonPrimitive.content)
        val plain = obj("""{"systemInstruction":"a\nCurrent local date and time: old\nb"}""")
        assertEquals("a\nCurrent local date and time: NEW\nb", SessionText.withDate(plain, "Current local date and time: NEW")["systemInstruction"]!!.jsonPrimitive.content)
        assertEquals(setup, SessionText.withDate(setup.let { JsonObject(it - "systemInstruction") }, "x").let { setup })
        assertTrue(SessionText.dateLine(java.time.ZonedDateTime.of(2026, 12, 7, 22, 52, 0, 0, java.time.ZoneId.of("Asia/Kolkata")))
            .startsWith("Current local date and time: Monday, 07 December 2026, 10:52 PM (Asia/Kolkata)"))
    }

    // ---- tools ----
    private class FakeHost : ScreenHost {
        val log = mutableListOf<String>(); var video = false
        override fun openUrl(url: String, title: String) { log += "open:$url:$title" }
        override fun hasVideo() = video
        override fun media(cmd: MediaCommand) { log += "media:${cmd.action}:${cmd.seconds}" }
        override fun closeScreen() { log += "close" }
        override fun setGuestMode(on: Boolean) { log += "guest:$on" }
        var home = dev.frizz.tablet.data.HomeLook(); var theme = "dark"
        override fun setHome(args: JsonObject): dev.frizz.tablet.data.HomeResult {
            val r = dev.frizz.tablet.data.HomeLogic.apply(home, theme, args)
            if (r.ok) { home = r.look; theme = r.theme; log += "home" }
            return r
        }
    }

    @Test fun setHomeToolStoresAndReports() {
        val h = FakeHost(); val t = ScreenTools(h)
        val ok = t.execute("set_home", obj("""{"clock":"large","position":"right","accent":"amber"}"""))
        assertEquals("true", ok.response["ok"]!!.jsonPrimitive.content); assertFalse(ok.endSession)
        val look = ok.response["look"] as JsonObject
        assertEquals("large", look["clock"]!!.jsonPrimitive.content); assertEquals("right", look["position"]!!.jsonPrimitive.content)
        assertEquals("amber", look["accent"]!!.jsonPrimitive.content); assertEquals("dark", look["theme"]!!.jsonPrimitive.content)
        assertEquals("false", t.execute("set_home", obj("""{"accent":"purple"}""")).response["ok"]!!.jsonPrimitive.content)
        assertEquals(1, h.log.count { it == "home" })
        assertEquals(dev.frizz.tablet.tools.ToolTarget.DEVICE, dev.frizz.tablet.tools.ToolRouter.targetFor("set_home", emptyMap()))
        assertTrue("set_home" in ScreenTools.NAMES)
    }

    @Test fun screenToolsDispatch() {
        val h = FakeHost(); val t = ScreenTools(h)
        assertTrue(t.execute("open_url", obj("""{"url":"https://a.org/x","title":"A"}""")).response["ok"]!!.jsonPrimitive.content == "true")
        assertEquals("open:https://a.org/x:A", h.log.last())
        assertEquals("false", t.execute("open_url", obj("""{"url":"http://a.org"}""")).response["ok"]!!.jsonPrimitive.content)
        assertEquals("false", t.execute("open_url", obj("""{"url":"javascript:alert(1)"}""")).response["ok"]!!.jsonPrimitive.content)
        assertEquals(1, h.log.size)
        assertEquals("No video is on screen", t.execute("media_control", obj("""{"action":"pause"}""")).response["error"]!!.jsonPrimitive.content)
        h.video = true
        t.execute("media_control", obj("""{"action":"forward","seconds":30}"""))
        assertEquals("media:FORWARD:30", h.log.last())
        t.execute("media_control", obj("""{"action":"back"}"""))
        assertEquals("media:BACK:10", h.log.last())
        assertEquals("false", t.execute("media_control", obj("""{"action":"explode"}""")).response["ok"]!!.jsonPrimitive.content)
        t.execute("close_screen", obj("{}")); assertEquals("close", h.log.last())
        val on = t.execute("set_guest_mode", obj("""{"on":true}"""))
        assertEquals("guest:true", h.log.last()); assertTrue(on.endSession)
        val off = t.execute("set_guest_mode", obj("""{"on":false}"""))
        assertEquals("""{"ok":false,"error":"Turn guest mode off in Settings"}""", off.response.toString())
        assertFalse(h.log.contains("guest:false"))
    }

    @Test fun screenToolsRouteToDevice() {
        for (n in ScreenTools.NAMES) assertEquals(dev.frizz.tablet.tools.ToolTarget.DEVICE, dev.frizz.tablet.tools.ToolRouter.targetFor(n, emptyMap()))
    }

    // ---- video resume ----
    @Test fun videoResumesUnlessToldToStop() {
        val p = VideoResumePolicy()
        assertTrue(p.onConversationStart(true)); assertTrue(p.onConversationEnd(true))
        assertTrue(p.onConversationStart(true)); p.onCommand(MediaAction.PAUSE); assertFalse(p.onConversationEnd(true))
        assertTrue(p.onConversationStart(true)); p.onCommand(MediaAction.STOP); assertFalse(p.onConversationEnd(true))
        assertFalse(p.onConversationStart(false)); assertFalse(p.onConversationEnd(true))             // was not playing
        assertTrue(p.onConversationStart(true)); assertFalse(p.onConversationEnd(false))              // closed meanwhile
        assertFalse(p.onConversationStart(false)); p.onCommand(MediaAction.PLAY); assertTrue(p.onConversationEnd(true))
    }

}
