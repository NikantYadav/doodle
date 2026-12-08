package dev.frizz.tablet

import dev.frizz.tablet.data.Glance
import dev.frizz.tablet.data.LifeBlock
import dev.frizz.tablet.data.LifeDay
import dev.frizz.tablet.data.NudgeLogic
import dev.frizz.tablet.data.NudgePrefs
import dev.frizz.tablet.data.NudgeSound
import dev.frizz.tablet.data.TodayLogic
import dev.frizz.tablet.net.HubParsing
import dev.frizz.tablet.ui.clockText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NudgeTest {
    private val h = 3600_000L
    private val day = LifeDay("ok", "2026-12-08", listOf(LifeBlock(9 * h, "Deep work"), LifeBlock(13 * h, "Lunch")), listOf("Protein"), 2)

    @Test fun timesAreCheckedAndPadded() {
        assertEquals("08:05", NudgeLogic.time(" 8:05 "))
        assertNull(NudgeLogic.time("24:00"))
        assertNull(NudgeLogic.time("12:60"))
        assertNull(NudgeLogic.time("noon"))
        assertEquals(listOf("09:00", "13:00"), NudgeLogic.times(listOf("13:00", "9:00", "13:00", "x")))
        assertEquals(NudgeLogic.MAX_CHECKINS, NudgeLogic.times((1..9).map { "$it:00" }).size)
    }

    @Test fun queryCarriesTheSettings() {
        assertEquals(
            "&nudges=1&today=1&blocks=all&headsup=1&morning=08:35&checkins=14:00,20:30&quiet=00:45-08:15",
            NudgeLogic.query(NudgePrefs()),
        )
        assertEquals(
            "&nudges=0&today=1&blocks=key&headsup=0&morning=off&checkins=off&quiet=off",
            NudgeLogic.query(NudgePrefs(on = false, blocks = "key", headsUp = false, morningOn = false, checkins = emptyList(), quietOn = false)),
        )
        // everything off: the hub is not asked at all
        assertEquals("", NudgeLogic.query(NudgePrefs(on = false, today = false)))
    }

    @Test fun mediaTurnsVoiceIntoAChime() {
        assertEquals(NudgeSound.VOICE, NudgeLogic.sound(NudgePrefs(), mediaPlaying = false))
        assertEquals(NudgeSound.CHIME, NudgeLogic.sound(NudgePrefs(), mediaPlaying = true))
        assertEquals(NudgeSound.VOICE, NudgeLogic.sound(NudgePrefs(chimeOverMedia = false), mediaPlaying = true))
        assertEquals(NudgeSound.CHIME, NudgeLogic.sound(NudgePrefs(sound = "chime"), mediaPlaying = false))
        assertEquals(NudgeSound.SILENT, NudgeLogic.sound(NudgePrefs(sound = "silent"), mediaPlaying = false))
    }

    @Test fun glanceFollowsTheTabletsClock() {
        assertEquals(Glance(null, LifeBlock(9 * h, "Deep work"), listOf("Protein"), 2), TodayLogic.glance(day, 8 * h, 8 * h, "2026-12-08"))
        assertEquals(Glance("Deep work", LifeBlock(13 * h, "Lunch"), listOf("Protein"), 2), TodayLogic.glance(day, 9 * h, 9 * h, "2026-12-08"))
        assertEquals(Glance("Lunch", null, listOf("Protein"), 2), TodayLogic.glance(day, 13 * h, 14 * h, "2026-12-08"))
    }

    @Test fun glanceHidesWhatItCannotTrust() {
        assertNull(TodayLogic.glance(null, 0, 0, "2026-12-08"))
        assertNull(TodayLogic.glance(LifeDay("error"), 0, 0, "2026-12-08"))
        assertNull(TodayLogic.glance(day, 8 * h, 15 * h, "2026-12-08"))                 // the hub has been away too long
        assertNull(TodayLogic.glance(day, 14 * h, 15 * h, "2026-12-09")?.left)          // yesterday's list is not today's
    }

    @Test fun leftLineIsShort() {
        fun line(left: List<String>?, tasks: Int?) = TodayLogic.leftLine(Glance(null, null, left, tasks))
        assertEquals("A, B, C +2  ·  1 task", line(listOf("A", "B", "C", "D", "E"), 1))
        assertEquals("2 tasks", line(emptyList(), 2))
        assertEquals("All done for today", line(emptyList(), 0))
        assertNull(line(null, null))
    }

    @Test fun hubAnswerIsParsed() {
        val r = HubParsing.parseEvents(
            """{"events":[],"now":5,"lifeos":{"status":"ok","date":"2026-12-08","blocks":[[32400000,"Deep work"],["x"]],"left":["Protein"],"tasks":2}}""",
        )
        assertEquals(LifeDay("ok", "2026-12-08", listOf(LifeBlock(32400000, "Deep work")), listOf("Protein"), 2), r.life)
        assertNull(HubParsing.parseEvents("""{"events":[],"now":5}""").life)             // an older hub
    }

    @Test fun clockTextFollowsTheClockSetting() {
        assertEquals("20:30", clockText("20:30", true))
        assertEquals("8:30 PM", clockText("20:30", false))
        assertEquals("12:45 AM", clockText("00:45", false))
    }
}
