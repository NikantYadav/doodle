package dev.frizz.tablet.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

val FrizzJson = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = false }

/** Response of GET /api/session. */
data class SessionInfo(
    val token: String,
    val wsUrl: String,
    val setup: JsonObject,
    val toolTargets: Map<String, String>,
    /** Short id of the Gemini API key the hub used for this token (null on older hubs). */
    val keyId: String? = null,
    /** Live model the hub chose for this session (without the "models/" prefix); null on older hubs. */
    val model: String? = null,
    /** Last moment the token can OPEN a session (epoch ms); null on older hubs (then the session is never cached). */
    val newSessionExpiresAt: Long? = null,
    val expiresAt: Long? = null,
    /** Raw Server-Timing header of the response (hub-side timings), for the log / About screen. */
    val serverTiming: String? = null,
)

/** Optional card from POST /api/tools/{name} or reminders; rendered on the ambient screen. */
data class UiCard(
    val type: String,
    val title: String? = null,
    val subtitle: String? = null,
    val image: String? = null,
    val items: List<String> = emptyList(),
    /** video: 11 char YouTube id. */
    val videoId: String? = null,
    /** article: https url of the original (null if missing or not https). */
    val url: String? = null,
    /** article: plain text paragraphs separated by blank lines. */
    val text: String? = null,
    /** panel */
    val panel: Panel? = null,
    /** mood: only tints the screen. */
    val mood: Mood? = null,
)

data class ToolResult(
    val result: JsonObject? = null,
    val ui: UiCard? = null,
    val error: String? = null,
    /** Machine-readable kind of [error], when the app can do something about it. */
    val code: String? = null,
)

data class HubEvent(val id: String, val type: String, val text: String, val at: Long)
data class EventsResponse(val events: List<HubEvent>, val now: Long, val life: dev.frizz.tablet.data.LifeDay? = null)

object HubParsing {
    fun parseSession(body: String): SessionInfo {
        val o = FrizzJson.parseToJsonElement(body).jsonObject
        val targets = (o["tool_targets"] as? JsonObject)
            ?.mapValues { it.value.jsonPrimitive.contentOrNull ?: "hub" } ?: emptyMap()
        return SessionInfo(
            token = o["token"]?.jsonPrimitive?.contentOrNull ?: "",
            wsUrl = o["ws_url"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("session response has no ws_url"),
            setup = o["setup"] as? JsonObject
                ?: throw IllegalArgumentException("session response has no setup"),
            toolTargets = targets,
            keyId = (o["key_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            model = (o["model"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: ((o["setup"] as? JsonObject)?.get("model") as? JsonPrimitive)?.contentOrNull
                    ?.removePrefix("models/")?.takeIf { it.isNotBlank() },
            newSessionExpiresAt = (o["new_session_expires_at"] as? JsonPrimitive)?.longOrNull,
            expiresAt = (o["expires_at"] as? JsonPrimitive)?.longOrNull,
        )
    }

    private val videoIdRe = Regex("^[A-Za-z0-9_-]{11}$")

    private fun str(o: JsonObject, k: String): String? =
        (o[k] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.contentOrNull?.takeIf { it.isNotBlank() }

    /** Tolerant card parser: a card of a known rich type that lacks its essentials degrades to a plain text card. */
    fun parseUiCard(e: JsonElement?): UiCard? {
        val o = e as? JsonObject ?: return null
        val type = str(o, "type") ?: "text"
        val base = UiCard(
            type = type,
            title = str(o, "title"),
            subtitle = str(o, "subtitle"),
            image = str(o, "image"),
            items = (o["items"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull ?: it.toString() } ?: emptyList(),
        )
        return when (type) {
            "video" -> {
                val id = str(o, "video_id")?.trim()
                if (id != null && videoIdRe.matches(id)) base.copy(videoId = id) else base.copy(type = "text")
            }
            "article" -> {
                val url = str(o, "url")?.let { dev.frizz.tablet.tools.UrlPolicy.normalize(it) }
                val text = str(o, "text")
                if (url == null && text == null) base.copy(type = "text") else base.copy(url = url, text = text)
            }
            "panel" -> {
                val p = PanelParsing.parse(o["panel"])
                if (p != null) base.copy(panel = p, title = base.title ?: p.title) else base.copy(type = "text")
            }
            "mood" -> base.copy(mood = PanelParsing.moodOf(str(o, "mood")))
            "keep" -> base.copy(mood = str(o, "mood")?.let { PanelParsing.moodOf(it) })     // null = leave the mood too
            "display" -> base.copy(type = "text")      // removed card type: shown as a plain text card with its title
            else -> base
        }
    }

    fun parseToolResult(body: String): ToolResult {
        val o = FrizzJson.parseToJsonElement(body).jsonObject
        val err = o["error"]?.let { if (it is JsonPrimitive) it.contentOrNull else it.toString() }
        return ToolResult(
            result = o["result"] as? JsonObject
                ?: (o["result"]?.let { JsonObject(mapOf("value" to it)) }),
            ui = parseUiCard(o["ui"]),
            error = err,
            code = (o["code"] as? JsonPrimitive)?.contentOrNull,
        )
    }

    fun parseEvents(body: String): EventsResponse {
        val o = FrizzJson.parseToJsonElement(body).jsonObject
        val events = (o["events"] as? JsonArray)?.map {
            val e = it.jsonObject
            HubEvent(
                id = e["id"]?.jsonPrimitive?.contentOrNull ?: "",
                type = e["type"]?.jsonPrimitive?.contentOrNull ?: "reminder",
                text = e["text"]?.jsonPrimitive?.contentOrNull ?: "",
                at = e["at"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        } ?: emptyList()
        return EventsResponse(events, o["now"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis(), parseLife(o["lifeos"]))
    }

    private fun parseLife(el: kotlinx.serialization.json.JsonElement?): dev.frizz.tablet.data.LifeDay? {
        val o = el as? JsonObject ?: return null
        fun text(e: kotlinx.serialization.json.JsonElement?) = (e as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        val blocks = (o["blocks"] as? JsonArray).orEmpty().mapNotNull { b ->
            val pair = b as? JsonArray ?: return@mapNotNull null
            val at = (pair.getOrNull(0) as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull
            val title = text(pair.getOrNull(1))
            if (at == null || title.isNullOrBlank()) null else dev.frizz.tablet.data.LifeBlock(at, title)
        }
        return dev.frizz.tablet.data.LifeDay(
            status = text(o["status"]) ?: "error",
            date = text(o["date"]).orEmpty(),
            blocks = blocks,
            left = (o["left"] as? JsonArray).orEmpty().mapNotNull { text(it) },
            tasks = text(o["tasks"])?.toIntOrNull() ?: 0,
        )
    }

    fun buildToolBody(args: JsonObject): String =
        JsonObject(mapOf("args" to args)).toString()
}

