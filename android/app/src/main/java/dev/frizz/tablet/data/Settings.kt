package dev.frizz.tablet.data

import android.content.Context
import android.content.SharedPreferences
import dev.frizz.tablet.wake.WakeModels
import dev.frizz.tablet.wake.WakeSensitivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class Settings(
    val hubUrl: String = "",
    val deviceKey: String = "",
    /** microWakeWord model id: a bundled one (hey_jarvis, okay_nabu, alexa, hey_mycroft), "custom" (imported) or "off". */
    val wakeWord: String = WakeModels.DEFAULT,
    /** 0..1, 0.5 = detection threshold as shipped with the model; higher = more detections and more false alarms. */
    val wakeSensitivity: Float = WakeSensitivity.DEFAULT,
    val muteWhileSpeaking: Boolean = true,
    val nightDim: Boolean = true,
    val idleTimeoutSec: Int = 12,
    /** "dark" (default), "light" or "system". */
    val theme: String = THEME_DARK,
    /** Night mode window (local hours, start inclusive, end exclusive; wraps midnight). */
    val nightStartHour: Int = 22,
    val nightEndHour: Int = 7,
    val use24h: Boolean = true,
) {
    val configured: Boolean get() = hubUrl.isNotBlank() && deviceKey.isNotBlank()
    val wakeWordEnabled: Boolean get() = wakeWord != WakeModels.OFF

    /** True when [hour] (0..23) is inside the night window. */
    fun isNightHour(hour: Int): Boolean = when {
        nightStartHour == nightEndHour -> false
        nightStartHour < nightEndHour -> hour in nightStartHour until nightEndHour
        else -> hour >= nightStartHour || hour < nightEndHour
    }

    companion object {
        const val THEME_DARK = "dark"
        const val THEME_LIGHT = "light"
        const val THEME_SYSTEM = "system"
    }
}

/** SharedPreferences-backed settings, readable synchronously from receivers/services. */
class SettingsStore private constructor(ctx: Context) {
    private val prefs: SharedPreferences = ctx.applicationContext.getSharedPreferences("frizz", Context.MODE_PRIVATE)
    init {
        // Leftovers of the Porcupine era (the access key is a credential, so do not keep it around).
        prefs.edit().remove("picovoiceKey").remove("keyword").remove("sensitivity").apply()
    }

    private val _flow = MutableStateFlow(load())
    val flow: StateFlow<Settings> = _flow.asStateFlow()
    val current: Settings get() = _flow.value

    private fun load() = Settings(
        hubUrl = prefs.getString("hubUrl", "") ?: "",
        deviceKey = prefs.getString("deviceKey", "") ?: "",
        wakeWord = WakeModels.normalizeId(prefs.getString("wakeWord", WakeModels.DEFAULT) ?: WakeModels.DEFAULT),
        wakeSensitivity = prefs.getFloat("wakeSensitivity", WakeSensitivity.DEFAULT).coerceIn(0f, 1f),
        muteWhileSpeaking = prefs.getBoolean("muteWhileSpeaking", true),
        nightDim = prefs.getBoolean("nightDim", true),
        idleTimeoutSec = prefs.getInt("idleTimeoutSec", 12),
        theme = (prefs.getString("theme", Settings.THEME_DARK) ?: Settings.THEME_DARK)
            .takeIf { it in listOf(Settings.THEME_DARK, Settings.THEME_LIGHT, Settings.THEME_SYSTEM) } ?: Settings.THEME_DARK,
        nightStartHour = prefs.getInt("nightStartHour", 22).coerceIn(0, 23),
        nightEndHour = prefs.getInt("nightEndHour", 7).coerceIn(0, 23),
        use24h = prefs.getBoolean("use24h", true),
    )

    fun save(s: Settings) {
        prefs.edit()
            .putString("hubUrl", s.hubUrl.trim())
            .putString("deviceKey", s.deviceKey.trim())
            .putString("wakeWord", s.wakeWord)
            .putFloat("wakeSensitivity", s.wakeSensitivity)
            .putBoolean("muteWhileSpeaking", s.muteWhileSpeaking)
            .putBoolean("nightDim", s.nightDim)
            .putInt("idleTimeoutSec", s.idleTimeoutSec)
            .putString("theme", s.theme)
            .putInt("nightStartHour", s.nightStartHour)
            .putInt("nightEndHour", s.nightEndHour)
            .putBoolean("use24h", s.use24h)
            .apply()
        _flow.value = load()
    }

    var eventsSince: Long
        get() = prefs.getLong("eventsSince", 0L)
        set(v) { prefs.edit().putLong("eventsSince", v).apply() }

    /** Recently announced reminder ids (persisted so a restart or since=0 never repeats a reminder). */
    var seenEventIds: List<String>
        get() = (prefs.getString("seenEventIds", "") ?: "").split('\n').filter { it.isNotEmpty() }
        set(v) { prefs.edit().putString("seenEventIds", v.takeLast(200).joinToString("\n")).apply() }

    companion object {
        @Volatile private var inst: SettingsStore? = null
        fun get(ctx: Context): SettingsStore =
            inst ?: synchronized(this) { inst ?: SettingsStore(ctx).also { inst = it } }
    }
}
