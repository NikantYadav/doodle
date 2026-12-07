package dev.frizz.tablet.wake

/** Pure logic of the diagnostics screen (unit tested). */
object WakeTuning {
    /** Result of the "say it 10 times" test. */
    data class Suggestion(val cutoff: Double, val sensitivity: Float, val hitsNow: Int, val hitsSuggested: Int, val attempts: Int, val note: String) {
        val changes get() = note.isNotEmpty() && !note.startsWith("Keep")
    }

    /**
     * [peaks] = highest 5-window average (0..1) of every attempt (0 when the model did not react at all);
     * a wake needs peak > cutoff. Picks the highest cutoff that still catches all but ~10 % of the attempts with a 10 %
     * safety margin, never below 0.60 (false alarms) and never above the current one (this only ever makes it easier).
     */
    fun suggest(peaks: List<Float>, manifestCutoff: Double, currentCutoff: Double, shift: Double = WakeSensitivity.BUNDLED_SHIFT): Suggestion? {
        if (peaks.isEmpty()) return null
        val sorted = peaks.sorted()
        val allowedMisses = peaks.size / 10
        val must = sorted[allowedMisses]
        val hitsNow = peaks.count { it > currentCutoff }
        var target = (must * 0.9).coerceIn(0.60, WakeSensitivity.MAX_CUTOFF)
        val note: String
        if (must < 0.15) {
            target = 0.60
            note = "The model hardly reacted to ${peaks.count { it < 0.15 }} of ${peaks.size} attempts, so no threshold can fix it. Check the mic level above (Auto gain, closer, another audio source) and run the self-test."
        } else if (target >= currentCutoff) {
            return Suggestion(currentCutoff, WakeSensitivity.sensitivityFor(manifestCutoff, currentCutoff, shift), hitsNow, hitsNow, peaks.size,
                "Keep the current sensitivity: $hitsNow of ${peaks.size} attempts are above the threshold.")
        } else {
            note = "Lower the threshold to ${"%.0f".format(target * 100)} % so that ${peaks.count { it > target }} of ${peaks.size} attempts would wake it."
        }
        val t = minOf(target, currentCutoff)
        return Suggestion(t, WakeSensitivity.sensitivityFor(manifestCutoff, t, shift), hitsNow, peaks.count { it > t }, peaks.size, note)
    }
}

/**
 * Segments "an attempt" out of the live meter: a stretch of mic activity (level well above the noise floor) and the highest
 * window average seen from its start until [TAIL_MS] after it ended. A missed wake word is an attempt with peak ~0, which
 * is exactly what must be counted. Feed [onSample] about 20x per second.
 */
class AttemptTracker(private val onAttempt: (peak: Float, loudDb: Float) -> Unit) {
    companion object {
        const val MARGIN_DB = 12f
        const val MIN_ACTIVE_MS = 200L
        const val MAX_ACTIVE_MS = 3500L
        const val QUIET_MS = 600L
        const val TAIL_MS = 900L
    }
    private var floorDb = -60f
    private var startedAt = -1L
    private var lastActive = 0L
    private var activeMs = 0L
    private var peak = 0
    private var loud = -90f
    private var lastT = -1L
    private var needQuiet = false
    private var quietRun = 0L

    fun onSample(tMs: Long, rmsDb: Float, avgU8: Int) {
        val dt = if (lastT < 0) 0L else tMs - lastT; lastT = tMs
        val active = rmsDb > floorDb + MARGIN_DB && rmsDb > -62f
        // The floor follows quiet down fast and noise up slowly (also while "active", so constant loud noise stops counting).
        floorDb += (rmsDb.coerceAtLeast(-85f) - floorDb) * (if (!active) (if (rmsDb < floorDb) 0.5f else 0.02f) else 0.003f)
        if (startedAt < 0) {
            if (needQuiet) { if (!active) { quietRun += dt; if (quietRun >= QUIET_MS) needQuiet = false } else quietRun = 0; return }
            if (active) { startedAt = tMs; lastActive = tMs; activeMs = 0; peak = avgU8; loud = rmsDb }
            return
        }
        if (avgU8 > peak) peak = avgU8
        if (active) { lastActive = tMs; activeMs += dt; if (rmsDb > loud) loud = rmsDb }
        val quietFor = tMs - lastActive
        if (quietFor >= QUIET_MS + TAIL_MS || tMs - startedAt > MAX_ACTIVE_MS + TAIL_MS) {
            if (activeMs >= MIN_ACTIVE_MS && activeMs <= MAX_ACTIVE_MS) onAttempt(peak / 255f, loud)
            else if (activeMs > MAX_ACTIVE_MS) { needQuiet = true; quietRun = 0 }   // long noise: wait for quiet before the next attempt
            startedAt = -1
        }
    }
}
