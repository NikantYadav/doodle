package dev.frizz.tablet.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps ONE unused Gemini session in memory (never on disk) so the next conversation does not wait for /api/session.
 *
 * Rules (CONTRACT.md "Session prefetch"), nothing else ever fetches:
 *  - fill at start, after a session ended ([onSessionEnded]) and after [discard];
 *  - refill when the cached session is within [REFILL_BEFORE_MS] of `new_session_expires_at` (one scheduled delay, no polling);
 *  - taking the cached session does NOT refill (the refill happens when that session ends, so quota is never wasted);
 *  - errors back off 1, 5, then 15 min (503 honours retry_after when longer); never a loop;
 *  - a session born inside its own refill window is not time-refilled (it would loop on a hub with a short window);
 *  - a session without `new_session_expires_at` (old hub) is never cached.
 */
class SessionPrefetcher(
    private val scope: CoroutineScope,
    /** Wall clock, epoch ms (comparable with `new_session_expires_at`). */
    private val now: () -> Long,
    private val fetch: suspend () -> SessionInfo,
    /** Identifies hub URL + key + guest mode; a cached session of another fingerprint is never handed out. */
    private val fingerprint: () -> String,
    private val enabled: () -> Boolean = { true },
    private val log: (String) -> Unit = {},
) {
    companion object {
        const val REFILL_BEFORE_MS = 2 * 60_000L
        const val SAFETY_MS = 3_000L
        val BACKOFF_MS = longArrayOf(60_000L, 5 * 60_000L, 15 * 60_000L)
    }

    class Cached(val info: SessionInfo, val fetchedAt: Long, val fingerprint: String)

    /** A session handed out by [take]; [ageMs] is how old it is. */
    class Taken(val info: SessionInfo, val ageMs: Long)

    private val lock = Any()
    private var cached: Cached? = null
    private var armed = true
    private var errors = 0
    private var retryAt = 0L
    private var job: Job? = null
    private var inflight: CompletableDeferred<Boolean>? = null
    private var generation = 0
    /** Fingerprint of a hub that sends no `new_session_expires_at` (old hub, token valid ~2 min): never prefetch against it again. */
    private var unsupportedFp: String? = null

    val hasCached: Boolean get() = synchronized(lock) { cached != null }
    val errorCount: Int get() = synchronized(lock) { errors }

    private fun usable(c: Cached?, t: Long): Boolean {
        c ?: return false
        if (c.fingerprint != fingerprint()) return false
        val exp = c.info.newSessionExpiresAt ?: return false
        return t < exp - SAFETY_MS
    }

    /** When the time-based refill is due, or null if none applies (session born inside its window). */
    private fun refillAt(c: Cached): Long? {
        val exp = c.info.newSessionExpiresAt ?: return null
        val at = exp - REFILL_BEFORE_MS
        return if (c.fetchedAt >= at) null else at
    }

    /** (Re)computes what to do next and schedules exactly one delayed fetch, or nothing. */
    fun poke() = synchronized(lock) {
        job?.cancel(); job = null
        if (!enabled() || inflight != null || unsupportedFp == fingerprint()) return@synchronized
        val t = now()
        val c = cached
        val wait: Long = when {
            !usable(c, t) -> if (armed) maxOf(0L, retryAt - t) else return@synchronized
            else -> {
                val at = refillAt(c!!) ?: return@synchronized
                maxOf(0L, at - t, retryAt - t)
            }
        }
        val gen = generation
        job = scope.launch {
            if (wait > 0) delay(wait)
            doFetch(gen)
        }
    }

    private suspend fun doFetch(gen: Int) {
        val done = CompletableDeferred<Boolean>()
        val fp: String
        synchronized(lock) {
            if (gen != generation || !enabled() || inflight != null || unsupportedFp == fingerprint()) return
            inflight = done
            fp = fingerprint()
        }
        var ok = false
        try {
            val info = fetch()
            val t = now()
            synchronized(lock) {
                if (gen == generation && fp == fingerprint()) {
                    if (info.newSessionExpiresAt == null) {
                        // An old hub's token can only open a session for ~2 minutes: caching it would be useless, and refetching
                        // would burn a session each time. Stay on mic buffering only for this hub.
                        unsupportedFp = fp; armed = false
                        log("hub sends no new_session_expires_at: prefetch off, buffering only")
                    } else {
                        cached = Cached(info, t, fp); armed = false; errors = 0; retryAt = 0L; ok = true
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            synchronized(lock) {
                if (gen == generation) {
                    val code = (e as? HubException)?.code ?: 0
                    var wait = BACKOFF_MS[minOf(errors, BACKOFF_MS.size - 1)]
                    if (code == 503) (e as HubException).retryAfterMs?.let { wait = maxOf(wait, it) }
                    errors++
                    retryAt = now() + wait
                    log("prefetch failed (${e.message}); next try in ${wait / 1000}s")
                }
            }
        } finally {
            synchronized(lock) { if (inflight === done) inflight = null }
            done.complete(ok)
        }
        poke()
    }

    /**
     * Hands out the cached session (and forgets it: single use). If a fetch is already running it is awaited for up to
     * [awaitMs]. Returns null when nothing usable is there; the caller then fetches a fresh one itself.
     */
    suspend fun take(awaitMs: Long = 4_000): Taken? {
        val running = synchronized(lock) { inflight }
        if (running != null && !usable(synchronized(lock) { cached }, now())) withTimeoutOrNull(awaitMs) { running.await() }
        return synchronized(lock) {
            val c = cached
            if (!usable(c, now())) return@synchronized null
            cached = null; armed = false
            job?.cancel(); job = null
            Taken(c!!.info, now() - c.fetchedAt)
        }
    }

    /** A conversation ended: the next session may be prefetched now. */
    fun onSessionEnded() { synchronized(lock) { armed = true }; poke() }

    /** Guest toggle, hub URL / key change, or a cached session that failed to open: drop it and fill again. */
    fun discard(refill: Boolean = true) {
        synchronized(lock) {
            generation++
            cached = null; armed = true; errors = 0; retryAt = 0L; unsupportedFp = null
            inflight = null
            job?.cancel(); job = null
        }
        if (refill) poke()
    }

    fun shutdown() = synchronized(lock) { generation++; job?.cancel(); job = null; cached = null }
}
