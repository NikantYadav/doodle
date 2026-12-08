package dev.frizz.tablet.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

enum class ClockSize(val key: String, val scale: Float) { HIDDEN("hidden", 0f), SMALL("small", 0.62f), NORMAL("normal", 1f), LARGE("large", 1.3f) }
enum class ClockPosition(val key: String) { LEFT("left"), CENTER("center"), RIGHT("right") }

/** Accent choices of set_home. No purple, violet, indigo, magenta or pink: they simply do not exist here. */
enum class HomeAccent(val key: String, val dark: Long, val light: Long) {
    DEFAULT("default", 0, 0),
    TEAL("teal", 0xFF45C2AE, 0xFF0C7A6C),
    GREEN("green", 0xFF4CBF86, 0xFF1A7F52),
    BLUE("blue", 0xFF6FA3D8, 0xFF2D6AA3),
    AMBER("amber", 0xFFE0A540, 0xFF8F5A00),
    RED("red", 0xFFEA5F57, 0xFFC02A22),
}

/** How the home screen looks (persisted; theme lives in Settings.theme and is passed alongside). */
data class HomeLook(
    val clock: ClockSize = ClockSize.NORMAL,
    val position: ClockPosition = ClockPosition.LEFT,
    val weather: Boolean = true,
    val greeting: Boolean = true,
    val date: Boolean = true,
    val pinned: Boolean = true,
    val accent: HomeAccent = HomeAccent.DEFAULT,
)

data class HomeResult(val ok: Boolean, val look: HomeLook, val theme: String, val error: String? = null)

/** Pure logic of the device tool `set_home` (CONTRACT.md "Home look"). Atomic: one bad value changes nothing. */
object HomeLogic {
    val CLOCKS = listOf("small", "normal", "large", "hidden", "smaller", "larger")
    val POSITIONS = listOf("left", "center", "right")
    val ACCENTS = HomeAccent.values().map { it.key }
    val THEMES = listOf("dark", "light", "system")
    private val FIELDS = listOf("clock", "position", "weather", "greeting", "date", "pinned", "accent", "theme", "reset")

    private fun text(e: kotlinx.serialization.json.JsonElement?): String? =
        (e as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()

    private fun flag(e: kotlinx.serialization.json.JsonElement?): Boolean? {
        val p = e as? JsonPrimitive ?: return null
        p.booleanOrNull?.let { return it }
        return when (p.contentOrNull?.trim()?.lowercase()) { "true", "on", "yes", "show", "1" -> true; "false", "off", "no", "hide", "0" -> false; else -> null }
    }

    private fun stepClock(c: ClockSize, up: Boolean): ClockSize {
        val order = listOf(ClockSize.SMALL, ClockSize.NORMAL, ClockSize.LARGE)
        if (c == ClockSize.HIDDEN) return if (up) ClockSize.SMALL else ClockSize.HIDDEN
        val i = order.indexOf(c) + if (up) 1 else -1
        return order[i.coerceIn(0, order.lastIndex)]
    }

    fun apply(cur: HomeLook, theme: String, args: JsonObject): HomeResult {
        fun fail(msg: String) = HomeResult(false, cur, theme, msg)
        val named = FIELDS.filter { args[it] != null && args[it] !is kotlinx.serialization.json.JsonNull }
        if (named.isEmpty()) return fail("Nothing to change. Give any of: ${FIELDS.joinToString(", ")}")

        var look = cur; var th = theme
        val reset = if ("reset" in named) (flag(args["reset"]) ?: return fail("reset must be true or false")) else false
        if (reset) { look = HomeLook(); th = "dark" }

        args["clock"]?.takeIf { "clock" in named }?.let { e ->
            look = look.copy(clock = when (val v = text(e)) {
                "small" -> ClockSize.SMALL; "normal" -> ClockSize.NORMAL; "large" -> ClockSize.LARGE; "hidden" -> ClockSize.HIDDEN
                "smaller" -> stepClock(look.clock, false); "larger" -> stepClock(look.clock, true)
                else -> return fail("clock '$v' is not valid. Choose one of: ${CLOCKS.joinToString(", ")}")
            })
        }
        args["position"]?.takeIf { "position" in named }?.let { e ->
            look = look.copy(position = when (val v = text(e)) {
                "left" -> ClockPosition.LEFT; "center", "centre", "middle" -> ClockPosition.CENTER; "right" -> ClockPosition.RIGHT
                else -> return fail("position '$v' is not valid. Choose one of: ${POSITIONS.joinToString(", ")}")
            })
        }
        for (k in listOf("weather", "greeting", "date", "pinned")) {
            if (k !in named) continue
            val b = flag(args[k]) ?: return fail("$k must be true or false")
            look = when (k) { "weather" -> look.copy(weather = b); "greeting" -> look.copy(greeting = b); "date" -> look.copy(date = b); else -> look.copy(pinned = b) }
        }
        args["accent"]?.takeIf { "accent" in named }?.let { e ->
            val v = text(e)
            val a = HomeAccent.values().firstOrNull { it.key == v } ?: return fail("accent '$v' is not available. Choose one of: ${ACCENTS.joinToString(", ")}")
            look = look.copy(accent = a)
        }
        args["theme"]?.takeIf { "theme" in named }?.let { e ->
            val v = text(e)
            th = THEMES.firstOrNull { it == v } ?: return fail("theme '$v' is not valid. Choose one of: ${THEMES.joinToString(", ")}")
        }
        return HomeResult(true, look, th)
    }

    fun toJson(look: HomeLook, theme: String): JsonObject = buildJsonObject {
        put("clock", look.clock.key); put("position", look.position.key)
        put("weather", look.weather); put("greeting", look.greeting); put("date", look.date); put("pinned", look.pinned)
        put("accent", look.accent.key); put("theme", theme)
    }

    // ---- persistence helpers (SharedPreferences strings) ----
    fun clockOf(k: String?) = ClockSize.values().firstOrNull { it.key == k } ?: ClockSize.NORMAL
    fun positionOf(k: String?) = ClockPosition.values().firstOrNull { it.key == k } ?: ClockPosition.LEFT
    fun accentOf(k: String?) = HomeAccent.values().firstOrNull { it.key == k } ?: HomeAccent.DEFAULT
}
