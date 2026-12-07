package dev.frizz.tablet.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Replaces the hub's `Current local date and time: ...` line in a (possibly old, prefetched) setup with the device time. */
object SessionText {
    const val PREFIX = "Current local date and time: "

    /** Same shape as the hub: `Monday, 07 December 2026, 10:52 PM (Asia/Kolkata).` */
    fun dateLine(now: ZonedDateTime): String =
        PREFIX + now.format(DateTimeFormatter.ofPattern("EEEE, dd MMMM yyyy, hh:mm a", Locale.ENGLISH)) + " (" + now.zone.id + ")."

    fun dateLine(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        dateLine(java.time.Instant.ofEpochMilli(epochMs).atZone(zone))

    /** Replaces the FIRST line starting with [PREFIX]; returns the text unchanged if there is none. */
    fun replaceDateLine(text: String, line: String): String {
        val lines = text.split("\n")
        val i = lines.indexOfFirst { it.startsWith(PREFIX) }
        if (i < 0) return text
        return lines.mapIndexed { k, l -> if (k == i) line else l }.joinToString("\n")
    }

    /** systemInstruction may be a plain string, `{parts:[{text}]}`, or `{role, parts:[...]}`. */
    fun withDate(setup: JsonObject, line: String): JsonObject {
        val si = setup["systemInstruction"] ?: setup["system_instruction"] ?: return setup
        val key = if (setup.containsKey("systemInstruction")) "systemInstruction" else "system_instruction"
        val replaced = rewrite(si, line, done = booleanArrayOf(false))
        return JsonObject(setup + (key to replaced))
    }

    private fun rewrite(e: JsonElement, line: String, done: BooleanArray): JsonElement = when {
        done[0] -> e
        e is JsonPrimitive && e.isString -> JsonPrimitive(replaceDateLine(e.content, line)).also { if (it.content != e.content) done[0] = true }
        e is JsonObject -> JsonObject(e.mapValues { (k, v) ->
            if (k == "text" && v is JsonPrimitive && v.isString && !done[0]) {
                val n = replaceDateLine(v.content, line); if (n != v.content) done[0] = true; JsonPrimitive(n)
            } else if (k == "parts" && v is JsonArray) rewrite(v, line, done) else v
        })
        e is JsonArray -> JsonArray(e.map { rewrite(it, line, done) })
        else -> e
    }
}
