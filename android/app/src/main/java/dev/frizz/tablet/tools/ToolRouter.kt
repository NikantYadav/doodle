package dev.frizz.tablet.tools

import dev.frizz.tablet.net.UiCard
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class ToolTarget { DEVICE, HUB }

/** Outcome of running a tool: the JSON given back to Gemini plus an optional card and session flags. */
data class ToolOutcome(
    val response: JsonObject,
    val ui: UiCard? = null,
    val endSession: Boolean = false,
)

/** Pure routing: picks "device" vs "hub" using the tool_targets map from /api/session. */
object ToolRouter {
    val KNOWN_DEVICE_TOOLS = setOf(
        "set_timer", "cancel_timer", "set_volume", "set_brightness",
        "open_app", "stop_listening", "get_device_status",
        "open_url", "media_control", "close_screen", "set_guest_mode", "show_lyrics", "set_home", "identify_song",
    )

    fun targetFor(name: String, targets: Map<String, String>): ToolTarget =
        when (targets[name]?.lowercase()) {
            "device" -> ToolTarget.DEVICE
            "hub" -> ToolTarget.HUB
            // Not declared by the hub: built-in device tools stay local, everything else goes to the hub.
            else -> if (name in KNOWN_DEVICE_TOOLS) ToolTarget.DEVICE else ToolTarget.HUB
        }
}

/** Dispatches a tool call to the device or hub executor. Executors never throw out of here. */
class ToolDispatcher(
    private val targets: () -> Map<String, String>,
    private val device: suspend (String, JsonObject) -> ToolOutcome,
    private val hub: suspend (String, JsonObject) -> ToolOutcome,
) {
    suspend fun dispatch(name: String, args: JsonObject): ToolOutcome =
        try {
            when (ToolRouter.targetFor(name, targets())) {
                ToolTarget.DEVICE -> device(name, args)
                ToolTarget.HUB -> hub(name, args)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolOutcome(errorJson(e.message ?: e.javaClass.simpleName))
        }
}

fun errorJson(msg: String): JsonObject = buildJsonObject {
    put("ok", false)
    put("error", msg)
}
