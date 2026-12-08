package dev.frizz.tablet.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

enum class SectionKind { TEXT, LIST, CHECKLIST, STATS, TABLE, PROGRESS, TIMELINE, STEPS, IMAGE, BARS, ACTIONS, HERO, TILES, COMPARE }

/** Colour mood of an answer (CONTRACT.md "Adaptive screen"). Unknown or missing = NEUTRAL. */
enum class Mood { NEUTRAL, WARM, COOL, FRESH, SUNNY, CALM, ALERT }

/** Optional hint of a section: the tablet decides when missing. */
enum class SectionWidth { HALF, FULL }

/** Icons an item may carry; anything else is dropped at parse time. */
enum class PanelIcon { SUN, CLOUD, RAIN, SNOW, STORM, FOG, WIND, MOON }

enum class Accent { BLUE, TEAL, VIOLET, AMBER, ROSE, GREEN }

/** [srcIndex] = index in the hub's array (the check endpoint addresses items by it, even when bad entries were skipped). */
data class PanelItem(
    val srcIndex: Int,
    val title: String = "",
    val detail: String = "",
    val value: String = "",
    val number: Double? = null,
    val max: Double? = null,
    val done: Boolean = false,
    val cells: List<String> = emptyList(),
    val say: String = "",
    val icon: PanelIcon? = null,
)

data class PanelSection(
    val srcIndex: Int,
    val kind: SectionKind,
    val title: String = "",
    val text: String = "",
    val image: String = "",
    val columns: List<String> = emptyList(),
    val items: List<PanelItem> = emptyList(),
    val width: SectionWidth? = null,
)

data class Panel(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val accent: Accent = Accent.BLUE,
    val sections: List<PanelSection> = emptyList(),
    val mood: Mood = Mood.NEUTRAL,
) {
    /** Checklists and steps are things people come back to: their answer stays longer on the home screen. */
    val sticky: Boolean get() = sections.any { it.kind == SectionKind.CHECKLIST || it.kind == SectionKind.STEPS }

    /** Returns a copy with one checklist item toggled (srcIndex addressing). */
    fun withChecked(section: Int, item: Int, done: Boolean): Panel = copy(sections = sections.map { s ->
        if (s.srcIndex != section) s else s.copy(items = s.items.map { if (it.srcIndex == item) it.copy(done = done) else it })
    })
}

/** Tolerant parser for the panel JSON of CONTRACT.md: enforces the limits and never throws. */
object PanelParsing {
    const val MAX_SECTIONS = 8
    const val MAX_ITEMS = 20
    const val MAX_STR = 500
    const val MAX_COLUMNS = 8

    private fun prim(e: JsonElement?): JsonPrimitive? = (e as? JsonPrimitive)?.takeIf { it !is JsonNull }

    private fun clip(s: String): String = if (s.length > MAX_STR) s.take(MAX_STR - 1) + "…" else s

    /** Any scalar becomes a string; objects/arrays/null become "". */
    private fun str(e: JsonElement?): String = prim(e)?.contentOrNull?.let { clip(it.trim()) } ?: ""

    private fun num(e: JsonElement?): Double? =
        prim(e)?.let { p -> p.doubleOrNull ?: p.contentOrNull?.trim()?.replace(',', '.')?.toDoubleOrNull() }
            ?.takeIf { it.isFinite() }

    private fun bool(e: JsonElement?): Boolean {
        val p = prim(e) ?: return false
        return p.booleanOrNull ?: when (p.contentOrNull?.trim()?.lowercase()) { "true", "yes", "1", "done" -> true; else -> false }
    }

    fun kindOf(s: String): SectionKind = when (s.trim().lowercase()) {
        "text" -> SectionKind.TEXT
        "checklist" -> SectionKind.CHECKLIST
        "stats" -> SectionKind.STATS
        "table" -> SectionKind.TABLE
        "progress" -> SectionKind.PROGRESS
        "timeline" -> SectionKind.TIMELINE
        "steps" -> SectionKind.STEPS
        "image" -> SectionKind.IMAGE
        "bars" -> SectionKind.BARS
        "actions" -> SectionKind.ACTIONS
        "hero" -> SectionKind.HERO
        "tiles" -> SectionKind.TILES
        "compare" -> SectionKind.COMPARE
        else -> SectionKind.LIST // "list" and every unknown kind
    }

    fun moodOf(s: String?): Mood = when (s?.trim()?.lowercase()) {
        "warm" -> Mood.WARM; "cool" -> Mood.COOL; "fresh" -> Mood.FRESH; "sunny" -> Mood.SUNNY; "calm" -> Mood.CALM; "alert" -> Mood.ALERT
        else -> Mood.NEUTRAL
    }

    fun widthOf(s: String?): SectionWidth? = when (s?.trim()?.lowercase()) { "half" -> SectionWidth.HALF; "full" -> SectionWidth.FULL; else -> null }

    fun iconOf(s: String?): PanelIcon? = when (s?.trim()?.lowercase()) {
        "sun" -> PanelIcon.SUN; "cloud" -> PanelIcon.CLOUD; "rain" -> PanelIcon.RAIN; "snow" -> PanelIcon.SNOW
        "storm" -> PanelIcon.STORM; "fog" -> PanelIcon.FOG; "wind" -> PanelIcon.WIND; "moon" -> PanelIcon.MOON
        else -> null
    }

    fun accentOf(s: String?): Accent = when (s?.trim()?.lowercase()) {
        "teal", "cyan" -> Accent.TEAL
        "violet", "purple" -> Accent.VIOLET
        "amber", "orange", "yellow" -> Accent.AMBER
        "rose", "red", "pink" -> Accent.ROSE
        "green" -> Accent.GREEN
        else -> Accent.BLUE
    }

    fun slug(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(48)

    private fun item(i: Int, e: JsonElement): PanelItem? = when {
        e is JsonObject -> PanelItem(
            srcIndex = i, title = str(e["title"]), detail = str(e["detail"]), value = str(e["value"]),
            number = num(e["number"]), max = num(e["max"]), done = bool(e["done"]),
            cells = (e["cells"] as? JsonArray)?.take(MAX_COLUMNS)?.map { str(it) } ?: emptyList(),
            say = str(e["say"]), icon = iconOf(str(e["icon"])),
        )
        prim(e) != null -> PanelItem(srcIndex = i, title = str(e))
        else -> null
    }

    private fun section(i: Int, e: JsonElement): PanelSection? {
        val o = e as? JsonObject ?: return null
        val items = (o["items"] as? JsonArray)?.take(MAX_ITEMS)?.mapIndexedNotNull { k, it -> item(k, it) } ?: emptyList()
        return PanelSection(
            srcIndex = i, kind = kindOf(str(o["kind"])), title = str(o["title"]), text = str(o["text"]), image = str(o["image"]),
            columns = (o["columns"] as? JsonArray)?.take(MAX_COLUMNS)?.map { str(it) } ?: emptyList(),
            items = items, width = widthOf(str(o["width"])),
        )
    }

    /** Null only when [e] is not an object or has nothing to show at all. */
    fun parse(e: JsonElement?): Panel? {
        val o = e as? JsonObject ?: return null
        val sections = (o["sections"] as? JsonArray)?.take(MAX_SECTIONS)?.mapIndexedNotNull { i, s -> section(i, s) } ?: emptyList()
        val title = str(o["title"])
        if (sections.isEmpty() && title.isEmpty()) return null
        val id = slug(str(o["id"])).ifEmpty { slug(title) }.ifEmpty { "panel" }
        return Panel(id, title.ifEmpty { "Panel" }, str(o["subtitle"]), accentOf(str(o["accent"])), sections, moodOf(str(o["mood"])))
    }

    /** Fraction 0..1 for progress / bars. [scale] = fallback max (largest value in a bars section). */
    fun fraction(item: PanelItem, scale: Double): Float {
        val n = item.number ?: return 0f
        val m = item.max?.takeIf { it > 0 } ?: scale.takeIf { it > 0 } ?: 100.0
        return (n / m).toFloat().coerceIn(0f, 1f)
    }
}
