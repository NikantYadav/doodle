package dev.frizz.tablet

import dev.frizz.tablet.data.ClockPosition
import dev.frizz.tablet.data.ClockSize
import dev.frizz.tablet.data.HomeAccent
import dev.frizz.tablet.data.HomeLogic
import dev.frizz.tablet.data.HomeLook
import dev.frizz.tablet.net.FrizzJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeLookTest {
    private fun args(s: String): JsonObject = FrizzJson.parseToJsonElement(s).jsonObject
    private fun run(look: HomeLook, json: String, theme: String = "dark") = HomeLogic.apply(look, theme, args(json))

    @Test fun onlyNamedFieldsChange() {
        val start = HomeLook(clock = ClockSize.LARGE, weather = false)
        val r = run(start, """{"position":"center"}""")
        assertTrue(r.ok); assertEquals(start.copy(position = ClockPosition.CENTER), r.look); assertEquals("dark", r.theme)
    }

    @Test fun everyFieldAndSpelling() {
        val r = run(HomeLook(), """{"clock":"hidden","position":"Right","weather":false,"greeting":"off","date":"no","pinned":false,"accent":"Amber","theme":"light"}""")
        assertTrue(r.ok)
        assertEquals(HomeLook(ClockSize.HIDDEN, ClockPosition.RIGHT, weather = false, greeting = false, date = false, pinned = false, accent = HomeAccent.AMBER), r.look)
        assertEquals("light", r.theme)
        assertEquals(ClockPosition.CENTER, run(HomeLook(), """{"position":"centre"}""").look.position)
        assertTrue(run(HomeLook(), """{"weather":"true"}""").look.weather)
    }

    @Test fun smallerAndLargerStepAndStop() {
        fun step(c: ClockSize, w: String) = run(HomeLook(clock = c), """{"clock":"$w"}""").look.clock
        assertEquals(ClockSize.LARGE, step(ClockSize.NORMAL, "larger")); assertEquals(ClockSize.LARGE, step(ClockSize.LARGE, "larger"))
        assertEquals(ClockSize.SMALL, step(ClockSize.NORMAL, "smaller")); assertEquals(ClockSize.SMALL, step(ClockSize.SMALL, "smaller"))   // never hides by accident
        assertEquals(ClockSize.SMALL, step(ClockSize.HIDDEN, "larger")); assertEquals(ClockSize.HIDDEN, step(ClockSize.HIDDEN, "smaller"))
    }

    @Test fun resetRestoresEverythingThemeIncludedThenAppliesTheRest() {
        val messy = HomeLook(ClockSize.HIDDEN, ClockPosition.RIGHT, false, false, false, false, HomeAccent.RED)
        val r = run(messy, """{"reset":true}""", theme = "light")
        assertTrue(r.ok); assertEquals(HomeLook(), r.look); assertEquals("dark", r.theme)
        val r2 = run(messy, """{"reset":true,"clock":"large"}""", theme = "light")
        assertEquals(HomeLook(clock = ClockSize.LARGE), r2.look); assertEquals("dark", r2.theme)
        val r3 = run(messy, """{"reset":false,"date":true}""")
        assertEquals(messy.copy(date = true), r3.look)
    }

    @Test fun unknownAccentIsAnErrorListingTheChoicesAndChangesNothing() {
        val start = HomeLook(clock = ClockSize.LARGE)
        for (bad in listOf("purple", "violet", "pink", "magenta", "indigo", "rose", "")) {
            val r = run(start, """{"clock":"small","accent":"$bad"}""")
            assertFalse(bad, r.ok); assertEquals(start, r.look); assertEquals("dark", r.theme)
            for (k in listOf("default", "teal", "green", "blue", "amber", "red")) assertTrue("$bad: ${r.error}", r.error!!.contains(k))
        }
    }

    @Test fun invalidValuesAndEmptyCallsAreErrors() {
        assertFalse(run(HomeLook(), """{}""").ok)
        assertFalse(run(HomeLook(), """{"unknown":1}""").ok)
        assertFalse(run(HomeLook(), """{"clock":"gigantic"}""").ok)
        assertFalse(run(HomeLook(), """{"position":"up"}""").ok)
        assertFalse(run(HomeLook(), """{"weather":"maybe"}""").ok)
        assertFalse(run(HomeLook(), """{"theme":"sepia"}""").ok)
        assertFalse(run(HomeLook(), """{"reset":"perhaps"}""").ok)
        assertEquals(HomeLook(), run(HomeLook(), """{"clock":null,"accent":"x"}""").look)
    }

    @Test fun noHomeAccentIsPurpleOrPink() {
        assertEquals(listOf("default", "teal", "green", "blue", "amber", "red"), HomeLogic.ACCENTS)
    }

    @Test fun lookJsonListsEverything() {
        val j = HomeLogic.toJson(HomeLook(ClockSize.SMALL, ClockPosition.CENTER, accent = HomeAccent.TEAL), "system")
        assertEquals(setOf("clock", "position", "weather", "greeting", "date", "pinned", "accent", "theme"), j.keys)
        assertEquals("system", j["theme"]!!.jsonPrimitive.content); assertEquals("teal", j["accent"]!!.jsonPrimitive.content)
    }
}
