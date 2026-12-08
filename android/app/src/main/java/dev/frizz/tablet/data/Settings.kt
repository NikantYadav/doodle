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
    val idleTimeoutSec: Int = 12,
    /** "dark" (default), "light" or "system". */
    val theme: String = THEME_DARK,
    val use24h: Boolean = true,
    /** Guest mode: no memory / LifeOS / pinned items; sent as X-Frizz-Guest on every hub request. */
    val guestMode: Boolean = false,
    /** "lower" (default), "pause" or "none": what happens to music while talking to Frizz. */
    val duckMode: String = "lower",
    /** Reader body text size in sp. */
    val readerTextSp: Int = 22,
    /** Open the lyrics screen by itself when a song with lyrics plays. */
    val lyricsAuto: Boolean = true,
    /** Lyrics timing shift in ms (-3000..3000): positive = lyrics later (Bluetooth speakers lag). */
    val lyricsOffsetMs: Int = 0,
    /** Home screen look, changed by the set_home tool or reset in Settings > Display. */
    val home: HomeLook = HomeLook(),
) {
    val configured: Boolean get() = hubUrl.isNotBlank() && deviceKey.isNotBlank()
    val wakeWordEnabled: Boolean get() = wakeWord != WakeModels.OFF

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
        prefs.edit().remove("nightDim").remove("nightStartHour").remove("nightEndHour").remove("picovoiceKey").remove("keyword").remove("sensitivity").apply()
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
        idleTimeoutSec = prefs.getInt("idleTimeoutSec", 12),
        theme = (prefs.getString("theme", Settings.THEME_DARK) ?: Settings.THEME_DARK)
            .takeIf { it in listOf(Settings.THEME_DARK, Settings.THEME_LIGHT, Settings.THEME_SYSTEM) } ?: Settings.THEME_DARK,
        use24h = prefs.getBoolean("use24h", true),
        guestMode = prefs.getBoolean("guestMode", false),
        duckMode = prefs.getString("duckMode", "lower") ?: "lower",
        readerTextSp = prefs.getInt("readerTextSp", 22).coerceIn(16, 40),
        lyricsAuto = prefs.getBoolean("lyricsAuto", true),
        lyricsOffsetMs = prefs.getInt("lyricsOffsetMs", 0).coerceIn(-3000, 3000),
        home = HomeLook(
            clock = HomeLogic.clockOf(prefs.getString("homeClock", null)),
            position = HomeLogic.positionOf(prefs.getString("homePosition", null)),
            weather = prefs.getBoolean("homeWeather", true), greeting = prefs.getBoolean("homeGreeting", true),
            date = prefs.getBoolean("homeDate", true), pinned = prefs.getBoolean("homePinned", true),
            accent = HomeLogic.accentOf(prefs.getString("homeAccent", null)),
        ),
    )

    fun save(s: Settings) {
        prefs.edit()
            .putString("hubUrl", s.hubUrl.trim())
            .putString("deviceKey", s.deviceKey.trim())
            .putString("wakeWord", s.wakeWord)
            .putFloat("wakeSensitivity", s.wakeSensitivity)
            .putBoolean("muteWhileSpeaking", s.muteWhileSpeaking)
            .putInt("idleTimeoutSec", s.idleTimeoutSec)
            .putString("theme", s.theme)
            .putBoolean("use24h", s.use24h)
            .putBoolean("guestMode", s.guestMode)
            .putString("duckMode", s.duckMode)
            .putInt("readerTextSp", s.readerTextSp.coerceIn(16, 40))
            .putBoolean("lyricsAuto", s.lyricsAuto)
            .putInt("lyricsOffsetMs", s.lyricsOffsetMs.coerceIn(-3000, 3000))
            .putString("homeClock", s.home.clock.key).putString("homePosition", s.home.position.key)
            .putBoolean("homeWeather", s.home.weather).putBoolean("homeGreeting", s.home.greeting)
            .putBoolean("homeDate", s.home.date).putBoolean("homePinned", s.home.pinned)
            .putString("homeAccent", s.home.accent.key)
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
