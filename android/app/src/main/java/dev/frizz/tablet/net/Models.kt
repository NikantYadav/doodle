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
)

/** Optional card from POST /api/tools/{name} or reminders; rendered on the ambient screen. */
data class UiCard(
    val type: String,
    val title: String? = null,
    val subtitle: String? = null,
    val image: String? = null,
    val items: List<String> = emptyList(),
)

data class ToolResult(
    val result: JsonObject? = null,
    val ui: UiCard? = null,
    val error: String? = null,
)

data class HubEvent(val id: String, val type: String, val text: String, val at: Long)
data class EventsResponse(val events: List<HubEvent>, val now: Long)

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
        )
    }

    fun parseUiCard(e: JsonElement?): UiCard? {
        val o = e as? JsonObject ?: return null
        return UiCard(
            type = o["type"]?.jsonPrimitive?.contentOrNull ?: "text",
            title = o["title"]?.jsonPrimitive?.contentOrNull,
            subtitle = o["subtitle"]?.jsonPrimitive?.contentOrNull,
            image = o["image"]?.jsonPrimitive?.contentOrNull,
            items = (o["items"] as? JsonArray)?.map { it.jsonPrimitive.contentOrNull ?: it.toString() }
                ?: emptyList(),
        )
    }

    fun parseToolResult(body: String): ToolResult {
        val o = FrizzJson.parseToJsonElement(body).jsonObject
        val err = o["error"]?.let { if (it is JsonPrimitive) it.contentOrNull else it.toString() }
        return ToolResult(
            result = o["result"] as? JsonObject
                ?: (o["result"]?.let { JsonObject(mapOf("value" to it)) }),
            ui = parseUiCard(o["ui"]),
            error = err,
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
        return EventsResponse(events, o["now"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis())
    }

    fun buildToolBody(args: JsonObject): String =
        JsonObject(mapOf("args" to args)).toString()
}

