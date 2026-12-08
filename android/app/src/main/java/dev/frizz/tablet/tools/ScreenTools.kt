package dev.frizz.tablet.tools

import dev.frizz.tablet.media.MediaAction
import dev.frizz.tablet.media.MediaCommand
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** What the screen tools need from the app; implemented by the controller (and by fakes in tests). */
interface ScreenHost {
    fun openUrl(url: String, title: String)
    fun hasVideo(): Boolean
    fun media(cmd: MediaCommand)
    fun closeScreen()
    fun setGuestMode(on: Boolean)
    /** set_home: validates, stores and applies at once (see [dev.frizz.tablet.data.HomeLogic]). */
    fun setHome(args: JsonObject): dev.frizz.tablet.data.HomeResult
}

/** Device tools of CONTRACT.md "New device tools" (open_url, media_control, close_screen, set_guest_mode) and "Home look" (set_home). */
class ScreenTools(private val host: ScreenHost) {
    companion object {
        val NAMES = setOf("open_url", "media_control", "close_screen", "set_guest_mode", "set_home")
        const val GUEST_OFF_ERROR = "Turn guest mode off in Settings"
    }

    fun execute(name: String, args: JsonObject): ToolOutcome = when (name) {
        "open_url" -> {
            val url = UrlPolicy.normalize((args["url"] as? JsonPrimitive)?.contentOrNull)
            if (url == null) ToolOutcome(errorJson("Only https links can be opened"))
            else {
                val title = (args["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().take(120)
                host.openUrl(url, title)
                ToolOutcome(buildJsonObject { put("ok", true); put("host", UrlPolicy.host(url)) })
            }
        }
        "media_control" -> {
            val cmd = MediaCommand.parse(args)
            when {
                cmd == null -> ToolOutcome(errorJson("action must be play, pause, stop, forward, back or fullscreen"))
                !host.hasVideo() -> ToolOutcome(errorJson("No video is on screen"))
                else -> {
                    host.media(cmd)
                    ToolOutcome(buildJsonObject {
                        put("ok", true); put("action", cmd.action.name.lowercase())
                        if (cmd.action == MediaAction.FORWARD || cmd.action == MediaAction.BACK) put("seconds", cmd.seconds)
                    })
                }
            }
        }
        "close_screen" -> { host.closeScreen(); ToolOutcome(buildJsonObject { put("ok", true) }) }
        "set_guest_mode" -> {
            val on = (args["on"] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.lowercase()?.let { s -> s == "true" || s == "on" } }
            when (on) {
                true -> { host.setGuestMode(true); ToolOutcome(buildJsonObject { put("ok", true); put("guest", true) }, endSession = true) }
                false -> ToolOutcome(errorJson(GUEST_OFF_ERROR))
                null -> ToolOutcome(errorJson("on (true/false) is required"))
            }
        }
        "set_home" -> {
            val r = host.setHome(args)
            if (r.ok) ToolOutcome(buildJsonObject { put("ok", true); put("look", dev.frizz.tablet.data.HomeLogic.toJson(r.look, r.theme)) })
            else ToolOutcome(errorJson(r.error ?: "Nothing to change"))
        }
        else -> ToolOutcome(errorJson("Unknown tool: $name"))
    }
}
