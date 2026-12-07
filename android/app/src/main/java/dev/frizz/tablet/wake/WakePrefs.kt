package dev.frizz.tablet.wake

import android.content.Context
import android.media.AudioManager
import android.media.MediaRecorder

/** Selectable AudioRecord sources for the wake listener. */
enum class WakeSource(val id: String, val label: String, val media: Int, val aec: Boolean = false) {
    VOICE_RECOGNITION("VOICE_RECOGNITION", "Voice recognition (default)", MediaRecorder.AudioSource.VOICE_RECOGNITION),
    MIC("MIC", "Plain microphone", MediaRecorder.AudioSource.MIC),
    VOICE_COMMUNICATION("VOICE_COMMUNICATION", "Voice communication (echo cancelled, for music)", MediaRecorder.AudioSource.VOICE_COMMUNICATION, aec = true),
    UNPROCESSED("UNPROCESSED", "Unprocessed (raw)", MediaRecorder.AudioSource.UNPROCESSED);

    companion object {
        fun byId(id: String?) = entries.firstOrNull { it.id == id } ?: VOICE_RECOGNITION

        /** UNPROCESSED is optional on Android; everything else exists everywhere. */
        fun available(ctx: Context): List<WakeSource> {
            val unp = try {
                (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                    .getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
            } catch (_: Exception) { false }
            return entries.filter { it != UNPROCESSED || unp }
        }
    }
}

/** Persisted wake listener options that are not part of the shared Settings (audio source, software gain). */
class WakePrefs(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("frizz_wake", Context.MODE_PRIVATE)
    var source: WakeSource
        get() = WakeSource.byId(p.getString("source", null))
        set(v) { p.edit().putString("source", v.id).apply() }
    /** [AUTO] (default) = capped automatic gain, else a fixed software gain 0..[MAX_GAIN_DB] dB applied before the frontend. */
    var gainDb: Int
        get() = p.getInt("gainDb", AUTO).let { if (it == AUTO) AUTO else it.coerceIn(0, MAX_GAIN_DB) }
        set(v) { p.edit().putInt("gainDb", if (v == AUTO) AUTO else v.coerceIn(0, MAX_GAIN_DB)).apply() }

    companion object {
        const val AUTO = -1
        const val MAX_GAIN_DB = 30
        fun gainLabel(g: Int) = if (g == AUTO) "Auto" else if (g == 0) "Off (0 dB)" else "+$g dB"
    }
}

/** Fixed software gain with saturation (so a loud burst clips instead of wrapping around). */
object WakeGain {
    fun apply(buf: ShortArray, n: Int, gainDb: Int) {
        if (gainDb <= 0) return
        val g = Math.pow(10.0, gainDb / 20.0).toFloat()
        for (i in 0 until n) {
            val v = Math.round(buf[i] * g)
            buf[i] = if (v > 32767) 32767 else if (v < -32768) -32768 else v.toShort()
        }
    }
}

/**
 * Capped automatic gain in front of the frontend. Host evaluation (tools/wake/sweep.py): speech below about -70 dBFS
 * RMS loses detections to 16-bit/fixed-point quantisation in the frontend; a fixed boost fixes that but clips loud
 * speech (+20 dB: 94% -> 84% detection), so the gain follows a slow peak envelope, goes DOWN instantly when a frame
 * would clip and UP at 6 dB/s, never above [CAP_DB]. Must stay in sync with `agc()` in tools/wake/sweep.py.
 */
class WakeAgc(var gainDb: Float = 0f) {
    companion object {
        const val TARGET_DB = -12f   // wanted peak level
        const val CEIL_DB = -3f      // never let a frame peak above this
        const val CAP_DB = 24f
        const val UP_DB_PER_FRAME = 0.24f
        const val RELEASE_DB_PER_FRAME = 0.12f
    }
    private var envDb = -90f

    fun process(buf: ShortArray, n: Int) {
        var pk = 0
        for (i in 0 until n) { val a = Math.abs(buf[i].toInt()); if (a > pk) pk = a }
        val pdb = if (pk == 0) -90f else (20 * Math.log10(pk / 32768.0)).toFloat()
        envDb = maxOf(pdb, envDb - RELEASE_DB_PER_FRAME)
        val desired = (TARGET_DB - envDb).coerceIn(0f, CAP_DB)
        val limit = if (pk == 0) CAP_DB else maxOf(CEIL_DB - pdb, 0f)
        val tgt = minOf(desired, limit)
        val g0 = gainDb
        val g1 = if (tgt < g0) tgt else minOf(g0 + UP_DB_PER_FRAME, tgt)
        if (g0 == 0f && g1 == 0f) return
        val down = g1 < g0   // going down: apply the new gain from the first sample (a ramp would clip the start of a loud burst)
        for (i in 0 until n) {
            val g = Math.pow(10.0, ((if (down) g1 else g0 + (g1 - g0) * (i + 1) / n) / 20.0)).toFloat()
            val v = Math.round(buf[i] * g)
            buf[i] = if (v > 32767) 32767 else if (v < -32768) -32768 else v.toShort()
        }
        gainDb = g1
    }
}
