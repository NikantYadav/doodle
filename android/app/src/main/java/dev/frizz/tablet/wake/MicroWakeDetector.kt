package dev.frizz.tablet.wake

/**
 * Port of ESPHome's streaming-model detection logic (components/micro_wake_word/streaming_model.cpp):
 * a ring of the latest [windowSize] uint8 probabilities, a strict `sum > cutoff * windowSize` test, and the
 * `ignore_windows` counter that provides both the start-up warm-up and the post-detection refractory period.
 *
 * Call [onSlice] once for every 10 ms feature slice (not only when the model was invoked).
 */
class MicroWakeDetector(private val windowSize: Int, val cutoffU8: Int, private val warmupSlices: Int = WARMUP_SLICES) {
    companion object {
        /** ESPHome MIN_SLICES_BEFORE_DETECTION: 100 slices of 10 ms = 1 s. */
        const val WARMUP_SLICES = 100
        const val NO_PROBABILITY = -1
    }

    private val ring = IntArray(windowSize)
    private var last = 0
    private var ignoreWindows = -warmupSlices
    private var unprocessed = false

    /** @param newProbability uint8 model output (0..255) if the model was invoked on this slice, else [NO_PROBABILITY]. */
    fun onSlice(newProbability: Int): Boolean {
        if (newProbability != NO_PROBABILITY) {
            last = (last + 1) % windowSize
            ring[last] = newProbability
            unprocessed = true
        }
        // The counter only advances while the newest probability is below the cutoff, so a detection that keeps
        // the model "hot" cannot immediately retrigger.
        if (ring[last] < cutoffU8) ignoreWindows = minOf(ignoreWindows + 1, 0)
        if (unprocessed && ignoreWindows >= 0) {
            unprocessed = false
            var sum = 0
            for (p in ring) sum += p
            if (sum > cutoffU8 * windowSize) {
                reset()
                return true
            }
        }
        return false
    }

    fun reset() {
        ring.fill(0)
        ignoreWindows = -warmupSlices
        unprocessed = false
    }
}
