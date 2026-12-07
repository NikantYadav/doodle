package dev.frizz.tablet.lyrics

import dev.frizz.tablet.tools.ToolOutcome
import dev.frizz.tablet.tools.errorJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** What the show_lyrics tool needs from the app. */
interface LyricsHost {
    /** Opens (or closes) the lyrics screen and waits briefly for the lookup; never returns lyric text. */
    suspend fun showLyrics(on: Boolean): LyricsToolResult
}

sealed interface LyricsToolResult {
    data class Shown(val synced: Boolean) : LyricsToolResult
    data object Hidden : LyricsToolResult
    data object NoLyrics : LyricsToolResult
    data object NothingPlaying : LyricsToolResult
    data object NoAccess : LyricsToolResult
}

/** Device tool `show_lyrics(on: bool)` -> {"ok":true,"synced":bool} | {"ok":false,"error":"No lyrics found for this song"}. */
class LyricsTool(private val host: LyricsHost) {
    companion object {
        const val NAME = "show_lyrics"
        const val ERR_NO_LYRICS = "No lyrics found for this song"
        const val ERR_NOTHING = "No song is playing on this tablet"
        const val ERR_NO_ACCESS = "Notification access is off, so Frizz cannot see what is playing. Turn it on in Settings > Music."
    }

    suspend fun execute(args: JsonObject): ToolOutcome {
        val on = (args["on"] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.lowercase()?.let { s -> s == "true" || s == "on" } } ?: true
        return when (val r = host.showLyrics(on)) {
            is LyricsToolResult.Shown -> ToolOutcome(buildJsonObject { put("ok", true); put("synced", r.synced) })
            LyricsToolResult.Hidden -> ToolOutcome(buildJsonObject { put("ok", true); put("synced", false) })
            LyricsToolResult.NoLyrics -> ToolOutcome(errorJson(ERR_NO_LYRICS))
            LyricsToolResult.NothingPlaying -> ToolOutcome(errorJson(ERR_NOTHING))
            LyricsToolResult.NoAccess -> ToolOutcome(errorJson(ERR_NO_ACCESS))
        }
    }
}
