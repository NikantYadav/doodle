package dev.frizz.tablet.wake

/**
 * TFLite Micro audio frontend (vendored C sources, see app/src/main/cpp). Configured exactly like ESPHome's
 * micro_wake_word / microWakeWord training: 16 kHz, 30 ms window, [stepMs] step, 40 mel channels, noise reduction,
 * PCAN, log scale; output scaled to int8 with ESPHome's formula.
 */
class MicroFrontend(stepMs: Int = 10) : AutoCloseable {
    companion object {
        const val FEATURES = 40
        init { System.loadLibrary("mwwfrontend") }

        @JvmStatic private external fun nativeAbi(): String
        @JvmStatic private external fun nativeCreate(stepMs: Int): Long
        @JvmStatic private external fun nativeFree(h: Long)
        @JvmStatic private external fun nativeReset(h: Long)
        @JvmStatic private external fun nativeProcess(h: Long, pcm: ShortArray, len: Int, out: ByteArray): Int

        /** ABI of the native library that is really loaded (arm64-v8a on the SM-T515). */
        fun loadedAbi(): String = try { nativeAbi() } catch (e: Throwable) { "unavailable: ${e.javaClass.simpleName}" }

        fun maxSlices(samples: Int) = samples / 160 + 2
    }

    private var handle = nativeCreate(stepMs)

    init { if (handle == 0L) throw WakeModelException("Audio frontend init failed") }

    /** Appends the int8 feature slices (40 bytes each) for [len] samples to [out]; returns the number of slices. */
    fun process(pcm: ShortArray, len: Int, out: ByteArray): Int {
        check(handle != 0L) { "closed" }
        val n = nativeProcess(handle, pcm, len, out)
        if (n < 0) throw IllegalArgumentException("frontend buffer too small")
        return n
    }

    fun reset() { if (handle != 0L) nativeReset(handle) }

    override fun close() {
        if (handle != 0L) { nativeFree(handle); handle = 0L }
    }
}
