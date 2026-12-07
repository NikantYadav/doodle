package dev.frizz.tablet.wake

/**
 * Live numbers of whichever listener is running (the normal one, or the diagnostics probe). Plain volatile fields,
 * written by the capture thread every frame and polled by the UI; no flows so nothing recomposes 25 times a second.
 */
object WakeMeter {
    @Volatile var active = false
    @Volatile var source = ""
    @Volatile var abi = ""
    /** Input level before software gain, dBFS RMS / peak (-90 = digital silence). */
    @Volatile var rmsDb = -90f
    @Volatile var peakDb = -90f
    /** Latest model output (0..255) and the sliding window average that is compared with the cutoff (0..255). */
    @Volatile var probU8 = 0
    @Volatile var avgU8 = 0
    @Volatile var cutoffU8 = 0
    @Volatile var detections = 0
    /** Throughput, refreshed about once a second. Expected: 25 frames/s, 100 slices/s, 1.0 audio seconds per second. */
    @Volatile var framesPerSec = 0f
    @Volatile var slicesPerSec = 0f
    @Volatile var audioSecPerSec = 0f
    @Volatile var procMsAvg = 0f
    @Volatile var procMsMax = 0f
    @Volatile var zeroFrames = 0L
    @Volatile var frames = 0L
    @Volatile var silenced = false
    /** Software gain currently applied before the frontend (dB). */
    @Volatile var gainDb = 0f

    fun reset(src: String, cutoff: Int) {
        source = src; cutoffU8 = cutoff; rmsDb = -90f; peakDb = -90f; probU8 = 0; avgU8 = 0; detections = 0
        framesPerSec = 0f; slicesPerSec = 0f; audioSecPerSec = 0f; procMsAvg = 0f; procMsMax = 0f
        zeroFrames = 0; frames = 0; silenced = false; active = true
    }
}
