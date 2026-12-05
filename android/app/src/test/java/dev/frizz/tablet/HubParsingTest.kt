package dev.frizz.tablet

import dev.frizz.tablet.net.FrizzJson
import dev.frizz.tablet.net.HubParsing
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HubParsingTest {
    @Test fun parsesSession() {
        val s = HubParsing.parseSession(
            """{"token":"auth_tokens/x","ws_url":"wss://g/ws?access_token=auth_tokens/x",
                "setup":{"model":"models/m","tools":[{"functionDeclarations":[]}]},
                "tool_targets":{"play_music":"hub","set_timer":"device"}}"""
        )
        assertEquals("wss://g/ws?access_token=auth_tokens/x", s.wsUrl)
        assertEquals("models/m", s.setup["model"]!!.jsonPrimitive.content)
        assertEquals("device", s.toolTargets["set_timer"])
    }

    @Test fun parsesToolResultWithCard() {
        val r = HubParsing.parseToolResult(
            """{"result":{"playing":true},"ui":{"type":"now_playing","title":"Song","subtitle":"Artist","image":"http://i/x.jpg"}}"""
        )
        assertEquals("true", r.result!!["playing"]!!.jsonPrimitive.content)
        assertEquals("now_playing", r.ui!!.type)
        assertEquals("http://i/x.jpg", r.ui.image)
        assertNull(r.error)
    }

    @Test fun parsesListCardAndError() {
        val r = HubParsing.parseToolResult("""{"error":"boom","ui":{"type":"list","items":["a","b"]}}""")
        assertEquals("boom", r.error)
        assertEquals(listOf("a", "b"), r.ui!!.items)
    }

    @Test fun parsesEvents() {
        val e = HubParsing.parseEvents("""{"events":[{"id":"1","type":"reminder","text":"Call mom","at":1000}],"now":2000}""")
        assertEquals("Call mom", e.events[0].text)
        assertEquals(2000L, e.now)
    }

    @Test fun toolBodyWrapsArgs() {
        val args = FrizzJson.parseToJsonElement("""{"q":"x"}""").jsonObject
        assertEquals("""{"args":{"q":"x"}}""", HubParsing.buildToolBody(args))
        assertNotNull(args)
    }
}
