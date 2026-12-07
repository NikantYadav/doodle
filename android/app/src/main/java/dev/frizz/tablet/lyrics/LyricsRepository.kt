package dev.frizz.tablet.lyrics

sealed interface LookupResult {
    data class Found(val lyrics: Lyrics) : LookupResult
    data object Instrumental : LookupResult
    data object NotFound : LookupResult
    /** Network trouble: try again after [retryAfterMs] (back-off). Not cached. */
    data class Failed(val retryAfterMs: Long) : LookupResult
}

/**
 * Looks lyrics up: disk cache first (hits kept, misses remembered for a day), then lrclib in at most four requests:
 * get(as played) -> get(cleaned title, first artist) -> search(cleaned title, first artist) -> search(q). Stops at the first synced match.
 * Errors back off 30 s, 1 min, 2 min ... 10 min and are never cached.
 */
class LyricsRepository(
    private val api: LrcApi,
    private val store: LyricsStore,
    private val now: () -> Long,
) {
    companion object {
        const val MISS_TTL_MS = 24 * 3600_000L
        const val HIT_TTL_MS = 60L * 24 * 3600_000L
        const val BACKOFF_BASE_MS = 30_000L
        const val BACKOFF_MAX_MS = 10 * 60_000L
        const val MAX_REQUESTS = 4

        fun cacheKey(q: LyricsQuery): String =
            TitleCleaner.normalize(TitleCleaner.clean(q.title)) + "|" + TitleCleaner.normalize(TitleCleaner.firstArtist(q.artist)) + "|" + (q.durationSec / 2)
    }

    private var failures = 0
    private var blockedUntil = 0L

    private fun toLyrics(synced: String?, plain: String?): Lyrics? {
        val lines = LrcParser.parse(synced)
        val p = plain?.takeIf { it.isNotBlank() }
        if (lines.isEmpty() && p == null) {
            // some records only carry timed text in the "plain" field
            val fromPlain = LrcParser.parse(plain)
            return if (fromPlain.isEmpty()) null else Lyrics(fromPlain, null)
        }
        return Lyrics(lines.takeIf { it.isNotEmpty() }, p ?: lines.joinToString("\n") { it.text })
    }

    suspend fun lookup(q: LyricsQuery): LookupResult {
        val key = cacheKey(q)
        if (TitleCleaner.normalize(q.title).isEmpty()) return LookupResult.NotFound
        val t0 = now()
        store.read(key)?.let { e ->
            val age = t0 - e.savedAt
            when (e.kind) {
                CacheKind.MISS -> if (age in 0 until MISS_TTL_MS) return LookupResult.NotFound
                CacheKind.INSTRUMENTAL -> if (age in 0 until HIT_TTL_MS) return LookupResult.Instrumental
                CacheKind.SYNCED, CacheKind.PLAIN -> if (age in 0 until HIT_TTL_MS) toLyrics(e.synced, e.plain)?.let { return LookupResult.Found(it) }
            }
        }
        if (t0 < blockedUntil) return LookupResult.Failed(blockedUntil - t0)

        var requests = 0
        var best: LrcRecord? = null
        var instrumental = false
        var failed = false

        fun consider(r: LrcRecord?) {
            if (r == null) return
            if (r.instrumental && !r.hasText) { if (LyricsMatcher.acceptable(q, r)) instrumental = true; return }
            if (!r.hasText || !LyricsMatcher.acceptable(q, r)) return
            val b = best
            if (b == null || (b.synced.isNullOrBlank() && !r.synced.isNullOrBlank())) best = r
        }
        fun done() = !best?.synced.isNullOrBlank()

        val firstArtist = TitleCleaner.firstArtist(q.artist)
        val cleanTitle = TitleCleaner.clean(q.title)
        val dur = q.durationSec.takeIf { it > 0 }
        val album = q.album.takeIf { it.isNotBlank() }

        suspend fun <T> step(call: suspend () -> ApiResult<T>): T? {
            if (failed || requests >= MAX_REQUESTS) return null
            requests++
            return when (val r = call()) {
                is ApiResult.Ok -> r.value
                is ApiResult.NotFound -> null
                is ApiResult.Failure -> { failed = true; null }
            }
        }

        // 1. exact signature, then 2. cleaned title with the first artist alone (only if that differs)
        if (dur != null) {
            consider(step { api.get(q.title, q.artist, album, dur) })
            if (!done() && !failed && (cleanTitle != q.title || firstArtist != q.artist))
                consider(step { api.get(cleanTitle, firstArtist, album, dur) })
        }
        // 3. search by name, 4. free-text search
        if (!done() && !failed) step { api.search(cleanTitle, firstArtist, null) }?.let { l -> consider(LyricsMatcher.choose(q, l)) }
        if (!done() && !failed) step { api.search(null, null, "$cleanTitle $firstArtist") }?.let { l -> consider(LyricsMatcher.choose(q, l)) }

        val b = best
        return when {
            b != null -> {
                failures = 0
                val lyr = toLyrics(b.synced, b.plain)
                if (lyr == null) { store.write(key, CacheEntry(CacheKind.MISS, now())); LookupResult.NotFound }
                else {
                    store.write(key, CacheEntry(if (lyr.hasSynced) CacheKind.SYNCED else CacheKind.PLAIN, now(), b.synced?.takeIf { lyr.hasSynced }, b.plain))
                    LookupResult.Found(lyr)
                }
            }
            failed -> {
                failures++
                val wait = (BACKOFF_BASE_MS shl (failures - 1).coerceAtMost(5)).coerceAtMost(BACKOFF_MAX_MS)
                blockedUntil = now() + wait
                LookupResult.Failed(wait)
            }
            instrumental -> { failures = 0; store.write(key, CacheEntry(CacheKind.INSTRUMENTAL, now())); LookupResult.Instrumental }
            else -> { failures = 0; store.write(key, CacheEntry(CacheKind.MISS, now())); LookupResult.NotFound }
        }
    }
}
