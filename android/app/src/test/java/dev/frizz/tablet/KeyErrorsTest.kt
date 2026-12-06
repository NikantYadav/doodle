package dev.frizz.tablet

import dev.frizz.tablet.live.LiveMessages
import dev.frizz.tablet.net.HubParsing
import dev.frizz.tablet.net.KeyErrors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyErrorsTest {
    @Test fun quotaAndRateLimitTextIsKeyError() {
        assertTrue(KeyErrors.isKeyError(1011, "You exceeded your current quota, please check your plan"))
        assertTrue(KeyErrors.isKeyError(1011, "RESOURCE_EXHAUSTED: Resource has been exhausted"))
        assertTrue(KeyErrors.isKeyError(0, "Rate limit reached for requests"))
        assertTrue(KeyErrors.isKeyError(1008, "Too Many Requests"))
        assertTrue(KeyErrors.isKeyError(0, "Expected HTTP 101 response but was '429 '"))
    }

    @Test fun http429IsAlwaysKeyError() {
        assertTrue(KeyErrors.isKeyError(429, null))
        assertTrue(KeyErrors.isKeyError(429, ""))
    }

    @Test fun invalidKeyAndPermissionDenied() {
        assertTrue(KeyErrors.isKeyError(1008, "API key not valid. Please pass a valid API key."))
        assertTrue(KeyErrors.isKeyError(403, "(HTTP 403): {\"error\":{\"status\":\"PERMISSION_DENIED\"}}"))
        assertTrue(KeyErrors.isKeyError(0, "API_KEY_INVALID"))
        assertTrue(KeyErrors.isKeyError(401, "UNAUTHENTICATED"))
    }

    @Test fun otherFailuresAreNotKeyErrors() {
        assertFalse(KeyErrors.isKeyError(1011, "Internal error occurred"))
        assertFalse(KeyErrors.isKeyError(1006, "unexpected end of stream"))
        assertFalse(KeyErrors.isKeyError(1000, ""))
        assertFalse(KeyErrors.isKeyError(0, null))
        assertFalse(KeyErrors.isKeyError(403, "Forbidden")) // bare 403 could be an expired ephemeral token
        assertFalse(KeyErrors.isKeyError(0, "Timed out waiting for Gemini setupComplete"))
        assertFalse(KeyErrors.isKeyError(0, "error code 14290 something")) // 429 only as a standalone number
    }

    @Test fun reportBodyShape() {
        val o = Json.parseToJsonElement(KeyErrors.buildReportBody("ab12cd34", "quota exceeded", 1011)).jsonObject
        assertEquals("ab12cd34", o["key_id"]!!.jsonPrimitive.content)
        assertEquals("quota exceeded", o["error"]!!.jsonPrimitive.content)
        assertEquals(1011, o["code"]!!.jsonPrimitive.content.toInt())
        assertEquals(setOf("key_id", "error", "code"), o.keys)
    }

    @Test fun reportBodyOmitsUnknownCodeTruncatesAndRedactsSecrets() {
        val long = "quota " + "x".repeat(1000)
        val o = Json.parseToJsonElement(KeyErrors.buildReportBody("k", long, 0)).jsonObject
        assertFalse(o.containsKey("code"))
        assertEquals(KeyErrors.MAX_ERROR_CHARS, o["error"]!!.jsonPrimitive.content.length)

        val s = KeyErrors.sanitize("failed wss://g/ws?access_token=auth_tokens/abc123&x=1 and key=AIzaSyABCDEFGHIJKLMNOPQRSTUV")
        assertFalse(s.contains("abc123"))
        assertFalse(s.contains("AIzaSy"))
    }

    @Test fun sessionParsesOptionalKeyId() {
        val base = """"token":"t","ws_url":"wss://g","setup":{"model":"m"}"""
        assertEquals("1a2b3c4d", HubParsing.parseSession("""{"key_id":"1a2b3c4d",$base}""").keyId)
        assertNull(HubParsing.parseSession("""{$base}""").keyId)
        assertNull(HubParsing.parseSession("""{"key_id":null,$base}""").keyId)
    }

    @Test fun serverErrorFrameIsSurfaced() {
        val m = LiveMessages.parseServerMessage("""{"error":{"code":429,"message":"Quota exceeded","status":"RESOURCE_EXHAUSTED"}}""")
        assertTrue(m.error!!.startsWith(LiveMessages.SERVER_ERROR_PREFIX))
        assertTrue(KeyErrors.isKeyError(0, m.error))
    }

    @Test fun modelNotFoundIsReportable() {
        val t = "models/gemini-9-live is not found for API version v1beta, or is not supported for bidiGenerateContent"
        assertTrue(KeyErrors.isModelError(t))
        assertTrue(KeyErrors.isReportable(1008, t))
        assertTrue(KeyErrors.isModelError("{\"error\":{\"code\":404,\"status\":\"NOT_FOUND\",\"message\":\"model x\"}}"))
        assertTrue(KeyErrors.isModelError("Model is not supported for BidiGenerateContent"))
        assertFalse(KeyErrors.isKeyError(1008, t))
    }

    @Test fun notFoundWithoutModelIsNotReportable() {
        assertFalse(KeyErrors.isModelError("NOT_FOUND: session"))
        assertFalse(KeyErrors.isModelError(null))
        assertFalse(KeyErrors.isReportable(1006, "unexpected end of stream"))
    }

    @Test fun reportBodyIncludesModelWhenKnown() {
        val o = Json.parseToJsonElement(KeyErrors.buildReportBody("k1", "x is not found", 1008, "gemini-9-live")).jsonObject
        assertEquals("gemini-9-live", o["model"]!!.jsonPrimitive.content)
        val o2 = Json.parseToJsonElement(KeyErrors.buildReportBody("k1", "quota", 0, null)).jsonObject
        assertFalse(o2.containsKey("model"))
    }

    @Test fun sessionParsesModel() {
        val base = """"token":"t","ws_url":"wss://g","setup":{"model":"models/from-setup"}"""
        assertEquals("gemini-4-live", HubParsing.parseSession("""{"model":"gemini-4-live",$base}""").model)
        assertEquals("from-setup", HubParsing.parseSession("""{$base}""").model)
    }
}
