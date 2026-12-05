package dev.frizz.tablet

import dev.frizz.tablet.live.FunctionResponse
import dev.frizz.tablet.live.LiveMessages
import dev.frizz.tablet.net.FrizzJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMessagesTest {
    @Test fun setupMessageWrapsSetupObject() {
        val setup = buildJsonObject { put("model", "models/gemini-live"); put("inputAudioTranscription", buildJsonObject { }) }
        val o = FrizzJson.parseToJsonElement(LiveMessages.buildSetup(setup)).jsonObject
        assertEquals(setOf("setup"), o.keys)
        assertEquals("models/gemini-live", o["setup"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        assertTrue(o["setup"]!!.jsonObject.containsKey("inputAudioTranscription"))
    }

    @Test fun audioChunkMessageHasBase64AndMime() {
        val pcm = ByteArray(3200) { (it % 251).toByte() }
        val o = FrizzJson.parseToJsonElement(LiveMessages.buildAudioChunk(pcm)).jsonObject
        val audio = o["realtimeInput"]!!.jsonObject["audio"]!!.jsonObject
        assertEquals("audio/pcm;rate=16000", audio["mimeType"]!!.jsonPrimitive.content)
        assertArrayEquals(pcm, LiveMessages.decodeBase64(audio["data"]!!.jsonPrimitive.content))
    }

    @Test fun audioChunkRespectsLength() {
        val buf = ByteArray(100) { 7 }
        val o = FrizzJson.parseToJsonElement(LiveMessages.buildAudioChunk(buf, 40)).jsonObject
        val data = o["realtimeInput"]!!.jsonObject["audio"]!!.jsonObject["data"]!!.jsonPrimitive.content
        assertEquals(40, LiveMessages.decodeBase64(data).size)
    }

    @Test fun toolResponseShape() {
        val msg = LiveMessages.buildToolResponse(listOf(
            FunctionResponse("c1", "set_timer", buildJsonObject { put("ok", true) })
        ))
        val fr = FrizzJson.parseToJsonElement(msg).jsonObject["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray
        assertEquals(1, fr.size)
        assertEquals("c1", fr[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("set_timer", fr[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("true", fr[0].jsonObject["response"]!!.jsonObject["ok"]!!.jsonPrimitive.content)
    }

    @Test fun parsesToolCall() {
        val m = LiveMessages.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"abc","name":"set_timer","args":{"seconds":300,"label":"pasta"}},{"id":"d","name":"stop_listening"}]}}"""
        )
        assertEquals(2, m.toolCalls.size)
        assertEquals("abc", m.toolCalls[0].id)
        assertEquals("set_timer", m.toolCalls[0].name)
        assertEquals("300", m.toolCalls[0].args["seconds"]!!.jsonPrimitive.content)
        assertEquals(0, m.toolCalls[1].args.size)
    }

    @Test fun parsesSetupComplete() {
        assertTrue(LiveMessages.parseServerMessage("""{"setupComplete":{}}""").setupComplete)
        assertFalse(LiveMessages.parseServerMessage("""{"serverContent":{}}""").setupComplete)
    }

    @Test fun parsesAudioAndTranscriptionsInOneFrame() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val b64 = LiveMessages.encodeBase64(pcm)
        val m = LiveMessages.parseServerMessage(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$b64"}}]},
               "outputTranscription":{"text":"Hello"},"inputTranscription":{"text":"hi there"}}}"""
        )
        assertEquals(1, m.audio.size)
        assertArrayEquals(pcm, m.audio[0])
        assertEquals("Hello", m.outputTranscription)
        assertEquals("hi there", m.inputTranscription)
        assertFalse(m.turnComplete)
    }

    @Test fun parsesInterruptedAndTurnComplete() {
        assertTrue(LiveMessages.parseServerMessage("""{"serverContent":{"interrupted":true}}""").interrupted)
        val m = LiveMessages.parseServerMessage("""{"serverContent":{"turnComplete":true,"generationComplete":true}}""")
        assertTrue(m.turnComplete); assertTrue(m.generationComplete); assertFalse(m.interrupted)
    }

    @Test fun parsesGoAwayAndCancellation() {
        val g = LiveMessages.parseServerMessage("""{"goAway":{"timeLeft":"12.5s"}}""")
        assertTrue(g.goAway); assertEquals(12500L, g.goAwayTimeLeftMs)
        val c = LiveMessages.parseServerMessage("""{"toolCallCancellation":{"ids":["a","b"]}}""")
        assertEquals(listOf("a", "b"), c.cancelledToolIds)
    }

    @Test fun parsesResumptionUpdateOnlyWhenResumable() {
        assertEquals("h1", LiveMessages.parseServerMessage("""{"sessionResumptionUpdate":{"newHandle":"h1","resumable":true}}""").resumptionHandle)
        assertNull(LiveMessages.parseServerMessage("""{"sessionResumptionUpdate":{"newHandle":"h1","resumable":false}}""").resumptionHandle)
    }

    @Test fun garbageFrameYieldsErrorNotException() {
        assertNotNull(LiveMessages.parseServerMessage("not json").error)
    }

    @Test fun binaryFrameJsonDecodesLikeText() {
        // The WebSocket layer decodes binary frames with ByteString.utf8() and feeds the same parser.
        val json = """{"setupComplete":{}}"""
        val viaBytes = String(json.toByteArray(Charsets.UTF_8), Charsets.UTF_8)
        assertTrue(LiveMessages.parseServerMessage(viaBytes).setupComplete)
    }
}
