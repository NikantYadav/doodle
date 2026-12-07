package dev.frizz.tablet.apps

import dev.frizz.tablet.net.FrizzJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/** A Frizz-generated app: one self-contained HTML document run in the sandbox (see CONTRACT.md "Generated apps"). */
data class GenApp(
    val id: String,
    val title: String,
    val emoji: String,
    val version: Int,
    /** building | ready | failed */
    val status: String,
    val html: String,
    /** The app's saved state as JSON text (null = none). */
    val stateJson: String?,
    val error: String?,
) {
    val isReady get() = status == "ready" && html.isNotEmpty()
}

data class PinnedApp(val id: String, val title: String, val emoji: String)

object AppParsing {
    const val MAX_HTML = 300 * 1024
    const val MAX_STATE = 64 * 1024

    private fun s(o: JsonObject, k: String): String? =
        (o[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    /** Accepts `{"app":{...}}` or the bare app object. Null if there is no usable id. */
    fun parseApp(body: String): GenApp? = try {
        val root = FrizzJson.parseToJsonElement(body).jsonObject
        val o = (root["app"] as? JsonObject) ?: root
        val id = s(o, "id")?.takeIf { it.isNotBlank() }
        if (id == null) null else {
            val html = s(o, "html").orEmpty()
            val state = o["state"]?.takeIf { it !is JsonNull }
            GenApp(
                id = id, title = s(o, "title")?.take(120).orEmpty().ifBlank { "App" }, emoji = s(o, "emoji")?.take(8).orEmpty(),
                version = (o["version"] as? JsonPrimitive)?.intOrNull ?: 1,
                status = s(o, "status")?.lowercase().orEmpty().ifBlank { if (html.isNotEmpty()) "ready" else "building" },
                html = if (html.length > MAX_HTML) "" else html,
                stateJson = state?.toString()?.takeIf { it.length <= MAX_STATE },
                error = s(o, "error")?.take(300),
            )
        }
    } catch (_: Exception) { null }

    fun parsePinned(body: String): List<PinnedApp> = try {
        val arr = FrizzJson.parseToJsonElement(body).jsonObject["pinned"] as? JsonArray ?: JsonArray(emptyList())
        arr.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = s(o, "id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            PinnedApp(id, s(o, "title")?.take(80).orEmpty().ifBlank { "App" }, s(o, "emoji")?.take(8).orEmpty())
        }.take(12)
    } catch (_: Exception) { emptyList() }
}

/** What a page may ask of the native side. Everything is validated; nothing here reaches hub tools, keys or settings. */
sealed interface BridgeAction {
    data class Save(val json: String) : BridgeAction
    data class Load(val id: Int) : BridgeAction
    data class Say(val text: String) : BridgeAction
    data object Close : BridgeAction
    data class Error(val message: String) : BridgeAction
    data class Reject(val reason: String) : BridgeAction
}

/** Validates and size-limits every page -> native message. [lastTouchAt] = time of the last real touch event on the WebView. */
class BridgeValidator(private val now: () -> Long, private val lastTouchAt: () -> Long) {
    companion object {
        const val MAX_RAW = 72 * 1024
        const val MAX_SAY = 300
        const val MAX_ERROR = 500
        const val TOUCH_WINDOW_MS = 1500L
        const val SAY_GAP_MS = 1000L
        const val MAX_PER_SECOND = 60
    }

    private var lastSayAt = Long.MIN_VALUE / 2
    private var windowStart = 0L
    private var windowCount = 0

    fun handle(raw: String?): BridgeAction {
        if (raw == null || raw.length > MAX_RAW) return BridgeAction.Reject("size")
        val t = now()
        if (t - windowStart >= 1000) { windowStart = t; windowCount = 0 }
        if (++windowCount > MAX_PER_SECOND) return BridgeAction.Reject("rate")
        val o = try { FrizzJson.parseToJsonElement(raw) as? JsonObject } catch (_: Exception) { null }
            ?: return BridgeAction.Reject("json")
        return when ((o["t"] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
            "save" -> {
                val st = o["state"] ?: return BridgeAction.Reject("nostate")
                val text = st.toString()
                if (text.toByteArray(Charsets.UTF_8).size > AppParsing.MAX_STATE) BridgeAction.Reject("state too big")
                else BridgeAction.Save(text)
            }
            "load" -> {
                val id = ((o["id"] as? JsonPrimitive)?.intOrNull) ?: return BridgeAction.Reject("id")
                BridgeAction.Load(id)
            }
            "say" -> {
                val text = (o["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?.filter { !it.isISOControl() || it == ' ' }?.trim().orEmpty()
                when {
                    text.isEmpty() -> BridgeAction.Reject("empty")
                    text.length > MAX_SAY -> BridgeAction.Reject("too long")
                    t - lastTouchAt() > TOUCH_WINDOW_MS || lastTouchAt() <= 0L -> BridgeAction.Reject("no tap")
                    t - lastSayAt < SAY_GAP_MS -> BridgeAction.Reject("rate")
                    else -> { lastSayAt = t; BridgeAction.Say(text) }
                }
            }
            "close" -> BridgeAction.Close
            "error" -> BridgeAction.Error(
                ((o["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()).filter { !it.isISOControl() || it == ' ' }.take(MAX_ERROR)
            )
            else -> BridgeAction.Reject("type")
        }
    }
}
