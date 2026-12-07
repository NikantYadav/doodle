package dev.frizz.tablet.wake

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class WakeModelException(msg: String) : Exception(msg)

/**
 * The `.json` manifest that ships next to every microWakeWord / ESPHome `.tflite` (see
 * https://github.com/esphome/micro-wake-word-models). Only the fields the runtime needs are read.
 */
data class WakeManifest(
    val wakeWord: String,
    /** Probability (0..1) the sliding-window average has to exceed, as shipped with the model. */
    val probabilityCutoff: Double,
    /** Number of most recent model outputs that are averaged. */
    val slidingWindowSize: Int,
    /** Audio frontend step in ms (all official v2 models use 10). NOT the model's frames-per-invoke (its stride). */
    val featureStepMs: Int,
    val tensorArenaSize: Int,
) {
    companion object {
        fun parse(json: String): WakeManifest {
            val root: JsonObject = try {
                Json.parseToJsonElement(json).jsonObject
            } catch (e: Exception) {
                throw WakeModelException("Manifest is not valid JSON")
            }
            val micro = (root["micro"] as? JsonObject) ?: throw WakeModelException("Manifest has no \"micro\" section")
            val cutoff = micro["probability_cutoff"]?.jsonPrimitive?.doubleOrNull
                ?: throw WakeModelException("Manifest has no micro.probability_cutoff")
            if (cutoff <= 0.0 || cutoff > 1.0) throw WakeModelException("probability_cutoff must be in (0, 1]")
            val window = micro["sliding_window_size"]?.jsonPrimitive?.intOrNull ?: 5
            if (window !in 1..50) throw WakeModelException("sliding_window_size out of range")
            val step = micro["feature_step_size"]?.jsonPrimitive?.intOrNull ?: 10
            if (step !in 10..30) throw WakeModelException("feature_step_size must be 10..30 ms")
            val name = root["wake_word"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "Custom"
            return WakeManifest(name, cutoff, window, step, micro["tensor_arena_size"]?.jsonPrimitive?.intOrNull ?: 0)
        }

        /** A TFLite flatbuffer carries the file identifier "TFL3" at byte offset 4. */
        fun looksLikeTflite(b: ByteArray): Boolean =
            b.size in 1024..(8 * 1024 * 1024) && b[4] == 'T'.code.toByte() && b[5] == 'F'.code.toByte() &&
                b[6] == 'L'.code.toByte() && b[7] == '3'.code.toByte()
    }
}

/**
 * Maps the settings slider (0..1) to the detection threshold (probability the 5-window average has to exceed).
 *
 * Middle (0.5) is the *default threshold*: for the bundled models that is [BUNDLED_SHIFT] below the cutoff shipped in the
 * manifest (hey_jarvis 0.97 -> 0.87): on 2 h of real read speech (LibriSpeech) there were 0 false accepts down to 0.70
 * and TTS "Hey Jarvis" is detected equally well at 0.85 as at 0.97, while real mics/voices score lower than the TTS the
 * model was trained on. Left end = 0.995 (almost never), right end = 0.50 (very easy). Custom imports keep their own
 * cutoff at the middle ([shift] = 0).
 */
object WakeSensitivity {
    const val DEFAULT = 0.5f
    const val BUNDLED_SHIFT = 0.10
    const val MIN_CUTOFF = 0.50
    const val MAX_CUTOFF = 0.995

    fun shiftFor(modelId: String) = if (modelId == WakeModels.CUSTOM) 0.0 else BUNDLED_SHIFT

    fun baseCutoff(manifestCutoff: Double, shift: Double = BUNDLED_SHIFT) = (manifestCutoff - shift).coerceIn(MIN_CUTOFF, MAX_CUTOFF)

    fun effectiveCutoff(manifestCutoff: Double, sensitivity: Float, shift: Double = BUNDLED_SHIFT): Double {
        val base = baseCutoff(manifestCutoff, shift)
        val s = sensitivity.coerceIn(0f, 1f).toDouble()
        return if (s <= 0.5) MAX_CUTOFF + (base - MAX_CUTOFF) * (s / 0.5)
        else base + (MIN_CUTOFF - base) * ((s - 0.5) / 0.5)
    }

    /** Inverse of [effectiveCutoff] (for "apply the suggestion"). */
    fun sensitivityFor(manifestCutoff: Double, cutoff: Double, shift: Double = BUNDLED_SHIFT): Float {
        val base = baseCutoff(manifestCutoff, shift)
        val c = cutoff.coerceIn(MIN_CUTOFF, MAX_CUTOFF)
        val s = if (c >= base) 0.5 * (MAX_CUTOFF - c) / (MAX_CUTOFF - base).coerceAtLeast(1e-9)
        else 0.5 + 0.5 * (base - c) / (base - MIN_CUTOFF).coerceAtLeast(1e-9)
        return s.toFloat().coerceIn(0f, 1f)
    }

    /** ESPHome quantises the cutoff with a plain truncating `int(cutoff * 255)` and compares uint8 model outputs. */
    fun cutoffU8(cutoff: Double): Int = (cutoff * 255).toInt()
}
