package dev.frizz.tablet.lyrics

/** One timed lyric line. An empty [text] marks a pause (instrumental gap) and is shown as spacing. */
data class LrcLine(val timeMs: Long, val text: String)

/** Lyrics of one song: [synced] (sorted by time) and/or [plain]. Display-only: never logged, never sent anywhere. */
class Lyrics(val synced: List<LrcLine>?, val plain: String?) {
    val hasSynced: Boolean get() = !synced.isNullOrEmpty()

    /** Text without timestamps, for songs whose position cannot be trusted. */
    fun plainLines(): List<String> =
        if (!plain.isNullOrBlank()) plain.lines().map { it.trimEnd() }.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        else synced.orEmpty().map { it.text }.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }

    // No toString: lyric text must never end up in a log line.
    override fun toString(): String = "Lyrics(synced=${synced?.size ?: 0} lines, plain=${plain?.length ?: 0} chars)"
}

object LrcParser {
    private const val MAX_LINES = 2000
    private const val MAX_TIME_MS = 12L * 3600_000L
    private val stamp = Regex("""^(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?$""")
    private val prefix = Regex("""^\s*((?:\[[^\]]*]\s*)+)(.*)$""")
    private val tags = Regex("""\[([^\]]*)]""")
    private val wordTag = Regex("""<\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?>""")

    /** Parses LRC defensively. Returns an empty list when the text has no timed lines (then it is plain text). */
    fun parse(raw: String?): List<LrcLine> {
        if (raw.isNullOrBlank()) return emptyList()
        var offset = 0L
        val out = ArrayList<LrcLine>()
        for (line in raw.removePrefix("\uFEFF").lineSequence()) {
            val m = prefix.matchEntire(line.trimEnd('\r', '\n')) ?: continue
            val times = ArrayList<Long>(2)
            for (t in tags.findAll(m.groupValues[1])) {
                val body = t.groupValues[1].trim()
                val st = stamp.matchEntire(body)
                if (st != null) {
                    val min = st.groupValues[1].toLong(); val sec = st.groupValues[2].toLong()
                    val frac = st.groupValues[3]
                    val ms = when (frac.length) { 0 -> 0L; 1 -> frac.toLong() * 100; 2 -> frac.toLong() * 10; else -> frac.take(3).toLong() }
                    if (sec < 60) times += min * 60_000 + sec * 1000 + ms
                } else if (body.startsWith("offset", ignoreCase = true)) {
                    body.substringAfter(':', "").trim().removePrefix("+").toLongOrNull()?.let { offset = it }
                }
            }
            if (times.isEmpty()) continue
            val text = m.groupValues[2].replace(wordTag, "").replace(Regex("\\s+"), " ").trim()
            for (t in times) {
                if (out.size >= MAX_LINES) break
                out += LrcLine(t, text)
            }
        }
        if (out.isEmpty()) return out
        // LRC convention: a positive [offset:] makes the lyrics appear EARLIER, so effective time = stamp - offset.
        val shifted = out.map { LrcLine((it.timeMs - offset).coerceIn(0, MAX_TIME_MS), it.text) }.sortedBy { it.timeMs }
        // collapse runs of blank lines, drop a leading blank
        val res = ArrayList<LrcLine>(shifted.size)
        for (l in shifted) {
            if (l.text.isEmpty() && (res.isEmpty() || res.last().text.isEmpty())) continue
            res += l
        }
        return res
    }

    /** Index of the line playing at [positionMs] (last line whose time <= position), or -1 before the first line. */
    fun indexAt(lines: List<LrcLine>, positionMs: Long): Int {
        var lo = 0; var hi = lines.size - 1; var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= positionMs) { ans = mid; lo = mid + 1 } else hi = mid - 1
        }
        return ans
    }
}
