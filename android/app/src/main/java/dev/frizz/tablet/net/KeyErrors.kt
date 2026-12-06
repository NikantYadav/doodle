package dev.frizz.tablet.net

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Decides whether a Gemini Live failure was caused by the API KEY (quota / rate limit / invalid key), so the tablet
 * can tell the hub (POST /api/keys/report) and retry the session with a different key (GET /api/session?exclude=).
 * Pure Kotlin: unit-tested on the JVM.
 */
object KeyErrors {
    private val phrases = listOf(
        "resource_exhausted", "resource exhausted", "quota", "rate limit", "rate-limit", "ratelimit",
        "too many requests", "api key not valid", "api_key_invalid", "api key invalid", "invalid api key",
        "api key is invalid", "api key expired", "permission_denied", "permission denied", "unauthenticated",
    )
    /** Model-not-found style failures: the hub marks that MODEL unavailable (keys are not blamed) and picks the next one. */
    private val modelPhrases = listOf("is not found", "not supported for bidigeneratecontent")

    private val http429 = Regex("""(?<!\d)429(?!\d)""")
    private val secretParam = Regex("""(access_token|key)=[^&\s"')]+""", RegexOption.IGNORE_CASE)
    const val MAX_ERROR_CHARS = 300

    /**
     * [code] is an HTTP status or WebSocket close code (0 = unknown); [text] is the close reason / exception text.
     * 401/403/1011/1008 alone are NOT enough (expired ephemeral tokens and server hiccups look the same): the text must
     * name a quota / rate limit / key problem. HTTP 429 always counts.
     */
    fun isKeyError(code: Int, text: String?): Boolean {
        if (code == 429) return true
        val t = (text ?: "").lowercase()
        if (t.isEmpty()) return false
        if (http429.containsMatchIn(t)) return true
        return phrases.any { it in t }
    }

    /** True for "models/x is not found" / "not supported for bidiGenerateContent" / NOT_FOUND mentioning a model. */
    fun isModelError(text: String?): Boolean {
        val t = (text ?: "").lowercase()
        if (t.isEmpty()) return false
        if (modelPhrases.any { it in t }) return true
        return "not_found" in t && "model" in t
    }

    /** Anything worth telling the hub about (POST /api/keys/report): key problems and unavailable models. */
    fun isReportable(code: Int, text: String?): Boolean = isKeyError(code, text) || isModelError(text)

    /** Removes anything token/key-shaped before the text leaves the device. */
    fun sanitize(text: String?): String =
        secretParam.replace(text ?: "", "$1=[redacted]").replace(Regex("""AIza[0-9A-Za-z_\-]{20,}"""), "[redacted]")
            .replace(Regex("""auth_tokens/\S+"""), "auth_tokens/[redacted]").take(MAX_ERROR_CHARS)

    /** Body of POST /api/keys/report: {"key_id":..., "error":..., "code":<int, omitted when 0>, "model":<omitted when unknown>}. */
    fun buildReportBody(keyId: String, error: String?, code: Int, model: String? = null): String =
        JsonObject(buildMap {
            put("key_id", JsonPrimitive(keyId))
            put("error", JsonPrimitive(sanitize(error)))
            if (code > 0) put("code", JsonPrimitive(code))
            if (!model.isNullOrBlank()) put("model", JsonPrimitive(model))
        }).toString()
}
