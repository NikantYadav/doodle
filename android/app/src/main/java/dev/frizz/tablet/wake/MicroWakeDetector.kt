package dev.frizz.tablet.wake

/**
 * Port of ESPHome's streaming-model detection logic (components/micro_wake_word/streaming_model.cpp):
 * a ring of the latest [windowSize] uint8 probabilities, a strict `sum > cutoff * windowSize` test, and the
 * `ignore_windows` counter that provides both the start-up warm-up and the post-detection refractory period.
 *
 * Call [onSlice] once for every 10 ms feature slice (not only when the model was invoked).
 */
class MicroWakeDetector(
    private val windowSize: Int, val cutoffU8: Int,
    private val warmupSlices: Int = WARMUP_SLICES,
    private val refractorySlices: Int = REFRACTORY_SLICES,
) {
    companion object {
        /**
         * Block after (re)start. ESPHome uses 100 slices (1 s). Host test (tools/wake/startup.py): with 1 s a "Hey Jarvis" that
         * begins within ~0.4 s of a fresh start (e.g. right after the end-of-session chime) is DROPPED (40 % detected at t=0,
         * 80 % at 0.2 s), because the counter does not advance while the model is hot; 20 slices detect 100 % and gave 0
         * spurious wakes on noise/speech in 900 fresh starts.
         */
        const val WARMUP_SLICES = 20
        /** After a detection one utterance must not trigger twice: ESPHome's 100 slices (1 s). */
        const val REFRACTORY_SLICES = 100
        const val NO_PROBABILITY = -1
    }

    private val ring = IntArray(windowSize)
    private var last = 0
    private var ignoreWindows = -warmupSlices
    private var unprocessed = false
    private var peakSum = 0

    /** Highest window average seen since creation (0..255), whether or not a detection was allowed at that moment. */
    val peakAverage: Int get() = peakSum / windowSize

    /** @param newProbability uint8 model output (0..255) if the model was invoked on this slice, else [NO_PROBABILITY]. */
    fun onSlice(newProbability: Int): Boolean {
        if (newProbability != NO_PROBABILITY) {
            last = (last + 1) % windowSize
            ring[last] = newProbability
            unprocessed = true
            val sum = ring.sum()
            if (sum > peakSum) peakSum = sum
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

    /** Sliding-window average of the latest outputs (0..255) - what is compared with the cutoff. */
    val average: Int get() = ring.sum() / windowSize

    fun reset() {
        ring.fill(0)
        ignoreWindows = -refractorySlices
        unprocessed = false
    }
}
