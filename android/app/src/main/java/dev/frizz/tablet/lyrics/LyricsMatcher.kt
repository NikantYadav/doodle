package dev.frizz.tablet.lyrics

import kotlin.math.abs

/** What we know about the playing song; the only thing that ever leaves the device (track, artist, album, seconds). */
data class LyricsQuery(val title: String, val artist: String, val album: String, val durationMs: Long) {
    val durationSec: Int get() = if (durationMs > 0) Math.round(durationMs / 1000.0).toInt() else 0
}

/** Picks the right lrclib record: normalised title and artist, duration within about 3 s, synced preferred. */
object LyricsMatcher {
    const val DURATION_TOLERANCE_SEC = 3.0

    private fun titleScore(q: LyricsQuery, c: LrcRecord): Int {
        val ct = TitleCleaner.normalize(c.trackName)
        if (ct.isEmpty()) return 0
        val raw = TitleCleaner.normalize(q.title)
        val clean = TitleCleaner.normalize(TitleCleaner.clean(q.title))
        if (raw.isEmpty() && clean.isEmpty()) return 0
        val cc = TitleCleaner.normalize(TitleCleaner.clean(c.trackName))
        return when {
            ct == raw || ct == clean -> 3
            cc.isNotEmpty() && (cc == clean || cc == raw) -> 3
            else -> 0
        }
    }

    private fun artistMatches(q: LyricsQuery, c: LrcRecord): Boolean {
        val qa = TitleCleaner.normalize(q.artist)
        val ca = TitleCleaner.normalize(c.artistName)
        if (qa.isEmpty() || ca.isEmpty()) return false
        if (qa == ca) return true
        val qp = TitleCleaner.artistParts(q.artist).map { TitleCleaner.normalize(it) }.filter { it.isNotEmpty() }.toSet()
        val cp = TitleCleaner.artistParts(c.artistName).map { TitleCleaner.normalize(it) }.filter { it.isNotEmpty() }.toSet()
        return qp.any { it in cp } || qa in cp || ca in qp
    }

    private fun durationDiff(q: LyricsQuery, c: LrcRecord): Double? {
        val cd = c.durationSec ?: return null
        if (q.durationMs <= 0 || cd <= 0) return null
        return abs(q.durationMs / 1000.0 - cd)
    }

    /** Is [c] acceptable as THE record of [q]? (title equal after normalisation, artist compatible, duration close). */
    fun acceptable(q: LyricsQuery, c: LrcRecord): Boolean {
        if (titleScore(q, c) == 0) return false
        val dd = durationDiff(q, c)
        if (dd != null && dd > DURATION_TOLERANCE_SEC) return false
        if (artistMatches(q, c)) return true
        // Credits differ between services (film songs): accept only with the same album and a tight duration.
        val qb = TitleCleaner.normalize(q.album); val cb = TitleCleaner.normalize(c.albumName)
        return qb.isNotEmpty() && qb == cb && dd != null && dd <= 1.5
    }

    private fun score(q: LyricsQuery, c: LrcRecord): Double {
        var s = 0.0
        if (c.hasText && !c.synced.isNullOrBlank()) s += 100.0
        if (c.hasText && c.instrumental.not()) s += 20.0
        s += titleScore(q, c) * 5.0
        if (artistMatches(q, c)) s += 8.0
        val dd = durationDiff(q, c)
        s += if (dd == null) 0.0 else (4.0 - dd)
        if (TitleCleaner.normalize(q.album) == TitleCleaner.normalize(c.albumName) && c.albumName.isNotBlank()) s += 2.0
        return s
    }

    /** Best acceptable record, or null. Records with lyrics beat instrumental ones, synced beats plain. */
    fun choose(q: LyricsQuery, candidates: List<LrcRecord>): LrcRecord? =
        candidates.filter { acceptable(q, it) && (it.hasText || it.instrumental) }.maxByOrNull { score(q, it) }
}
