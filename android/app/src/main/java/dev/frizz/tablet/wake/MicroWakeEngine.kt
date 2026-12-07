package dev.frizz.tablet.wake

import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One microWakeWord model + its own audio frontend + detector. Feed 16 kHz PCM16 with [process].
 *
 * The models are *streaming*: they keep their state in TFLite resource variables (VAR_HANDLE / READ_VARIABLE /
 * ASSIGN_VARIABLE, initialised by CALL_ONCE) which persists across Interpreter.run() calls. Because of that a
 * fresh engine == a fresh state; there is no separate reset, [start][WakeWordEngine.start] simply builds a new one.
 */
class MicroWakeEngine(
    modelBytes: ByteArray,
    val manifest: WakeManifest,
    val cutoffU8: Int,
    maxChunkSamples: Int = 1024,
) : AutoCloseable {
    private val interpreter: Interpreter
    private val frontend: MicroFrontend
    private val detector = MicroWakeDetector(manifest.slidingWindowSize, cutoffU8)
    private val stride: Int
    private val modelIn: ByteBuffer
    private val modelOut = ByteBuffer.allocateDirect(1)
    private val features = ByteArray(MicroFrontend.maxSlices(maxChunkSamples) * MicroFrontend.FEATURES)
    private var stepIndex = 0

    /** Highest raw uint8 probability seen since creation (diagnostics / self-test). */
    @Volatile var maxProbability = 0
        private set
    @Volatile var invokeCount = 0L
        private set
    /** Latest raw model output (0..255) and the window average the detector compares with the cutoff. */
    @Volatile var lastProbability = 0
        private set
    val windowAverage: Int get() = detector.average
    val peakAverage: Int get() = detector.peakAverage
    /** Slices produced by the frontend (10 ms each). */
    @Volatile var sliceCount = 0L
        private set

    init {
        val model = ByteBuffer.allocateDirect(modelBytes.size).order(ByteOrder.nativeOrder()).put(modelBytes)
        model.rewind()
        val opts = Interpreter.Options().setNumThreads(1)
        interpreter = try { Interpreter(model, opts) } catch (e: Exception) {
            throw WakeModelException("TFLite could not load the model: ${e.message}")
        }
        try {
            // Same checks as ESPHome StreamingModel::load_model_().
            val inT = interpreter.getInputTensor(0)
            val s = inT.shape()
            if (s.size != 3 || s[0] != 1 || s[2] != MicroFrontend.FEATURES)
                throw WakeModelException("Unexpected model input shape ${s.toList()}, need [1, N, 40]")
            if (inT.dataType() != DataType.INT8) throw WakeModelException("Model input is not int8")
            val outT = interpreter.getOutputTensor(0)
            if (outT.shape().toList() != listOf(1, 1) || outT.dataType() != DataType.UINT8)
                throw WakeModelException("Model output must be a 1x1 uint8 probability")
            stride = s[1]
            modelIn = ByteBuffer.allocateDirect(stride * MicroFrontend.FEATURES).order(ByteOrder.nativeOrder())
            frontend = MicroFrontend(manifest.featureStepMs)
        } catch (e: Throwable) {
            interpreter.close()
            throw e
        }
    }

    /** Returns true as soon as the wake word is detected inside this chunk. */
    fun process(pcm: ShortArray, len: Int): Boolean {
        val n = frontend.process(pcm, len, features)
        sliceCount += n
        for (i in 0 until n) {
            modelIn.position(stepIndex * MicroFrontend.FEATURES)
            modelIn.put(features, i * MicroFrontend.FEATURES, MicroFrontend.FEATURES)
            stepIndex++
            var probability = MicroWakeDetector.NO_PROBABILITY
            if (stepIndex >= stride) {
                stepIndex = 0
                modelIn.rewind(); modelOut.rewind()
                interpreter.run(modelIn, modelOut)
                probability = modelOut.get(0).toInt() and 0xFF
                invokeCount++
                lastProbability = probability
                if (probability > maxProbability) maxProbability = probability
            }
            if (detector.onSlice(probability)) return true
        }
        return false
    }

    override fun close() {
        frontend.close()
        interpreter.close()
    }
}
