package dev.frizz.tablet.data

/** A timetable block as the hub sends it: when it starts and its name. */
data class LifeBlock(val atMs: Long, val title: String)

/** The "lifeos" object of GET /api/events. [status]: "ok", "off" (not set up on the hub) or "error". */
data class LifeDay(
    val status: String,
    val date: String = "",
    val blocks: List<LifeBlock> = emptyList(),
    val left: List<String> = emptyList(),
    val tasks: Int = 0,
)

/** What the home card shows at one moment. [left] and [tasks] are null once the hub's day is over. */
data class Glance(val now: String?, val next: LifeBlock?, val left: List<String>?, val tasks: Int?)

object TodayLogic {
    private const val STALE_MS = 6 * 3600_000L
    private const val BLOCK_REACH_MS = 18 * 3600_000L

    /** Null = nothing trustworthy to show. [todayIso] is the tablet's date, [fetchedAt] when [day] arrived. */
    fun glance(day: LifeDay?, fetchedAt: Long, nowMs: Long, todayIso: String): Glance? {
        if (day == null || day.status != "ok" || day.date.isEmpty() || nowMs - fetchedAt > STALE_MS) return null
        val now = day.blocks.lastOrNull { it.atMs <= nowMs && nowMs - it.atMs < BLOCK_REACH_MS }
        val next = day.blocks.firstOrNull { it.atMs > nowMs && it.atMs - nowMs < BLOCK_REACH_MS }
        val sameDay = day.date == todayIso
        if (now == null && next == null && !sameDay) return null
        return Glance(now?.title, next, day.left.takeIf { sameDay }, day.tasks.takeIf { sameDay })
    }

    /** "Protein, Water plants +2 · 2 tasks", "All done for today", or null when unknown. */
    fun leftLine(g: Glance, shown: Int = 3): String? {
        val left = g.left ?: return null
        val tasks = g.tasks ?: 0
        val names = left.take(shown).joinToString(", ") + if (left.size > shown) " +${left.size - shown}" else ""
        val taskText = if (tasks > 0) "$tasks ${if (tasks == 1) "task" else "tasks"}" else ""
        return listOf(names, taskText).filter { it.isNotEmpty() }.joinToString("  ·  ").ifEmpty { "All done for today" }
    }
}
