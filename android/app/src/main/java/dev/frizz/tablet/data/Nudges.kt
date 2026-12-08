package dev.frizz.tablet.data

/** Settings > LifeOS: what Frizz says without being asked, and the "today" card of the home screen. */
data class NudgePrefs(
    val on: Boolean = true,
    /** Block starts: "all", "key" or "off". */
    val blocks: String = "all",
    /** 15 minutes before blocks that need travelling. */
    val headsUp: Boolean = true,
    val morningOn: Boolean = true,
    val morning: String = "08:35",
    /** "What's left" times, empty = none. */
    val checkins: List<String> = listOf("14:00", "20:30"),
    val quietOn: Boolean = true,
    val quietFrom: String = "00:45",
    val quietTo: String = "08:15",
    /** "voice", "chime" or "silent" (card only). */
    val sound: String = "voice",
    /** With "voice": only chime while music or a video plays on the tablet. */
    val chimeOverMedia: Boolean = true,
    /** Show now / next / left on the home screen. */
    val today: Boolean = true,
)

enum class NudgeSound { VOICE, CHIME, SILENT }

object NudgeLogic {
    const val MAX_CHECKINS = 4
    private val TIME = Regex("""(\d{1,2}):(\d{2})""")

    /** "8:05" -> "08:05"; null when it is not a time of day. */
    fun time(s: String?): String? {
        val m = TIME.matchEntire(s?.trim().orEmpty()) ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        return if (h in 0..23 && min in 0..59) "%02d:%02d".format(java.util.Locale.US, h, min) else null
    }

    /** Valid times, sorted, no repeats, at most [MAX_CHECKINS]. */
    fun times(list: List<String>): List<String> = list.mapNotNull { time(it) }.distinct().sorted().take(MAX_CHECKINS)

    /** The hub's parameters of GET /api/events (CONTRACT.md). It sends nothing from LifeOS unless asked here. */
    fun query(p: NudgePrefs): String {
        if (!p.on && !p.today) return ""
        val checkins = times(p.checkins).joinToString(",").ifEmpty { "off" }
        return "&nudges=${if (p.on) 1 else 0}&today=${if (p.today) 1 else 0}" +
            "&blocks=${p.blocks}&headsup=${if (p.headsUp) 1 else 0}" +
            "&morning=${if (p.morningOn) p.morning else "off"}&checkins=$checkins" +
            "&quiet=${if (p.quietOn) "${p.quietFrom}-${p.quietTo}" else "off"}"
    }

    /** How a reminder is delivered right now. */
    fun sound(p: NudgePrefs, mediaPlaying: Boolean): NudgeSound = when (p.sound) {
        "silent" -> NudgeSound.SILENT
        "chime" -> NudgeSound.CHIME
        else -> if (mediaPlaying && p.chimeOverMedia) NudgeSound.CHIME else NudgeSound.VOICE
    }
}
