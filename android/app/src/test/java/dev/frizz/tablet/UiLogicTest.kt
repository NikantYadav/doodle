package dev.frizz.tablet

import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.net.WeatherParsing
import dev.frizz.tablet.net.WeatherParsing.Kind
import dev.frizz.tablet.ui.DominantColor
import dev.frizz.tablet.ui.tailText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLogicTest {
    @Test fun nightWindowWrapsMidnight() {
        val s = Settings(nightStartHour = 22, nightEndHour = 7)
        assertTrue(s.isNightHour(22)); assertTrue(s.isNightHour(23)); assertTrue(s.isNightHour(0)); assertTrue(s.isNightHour(6))
        assertFalse(s.isNightHour(7)); assertFalse(s.isNightHour(12)); assertFalse(s.isNightHour(21))
        val day = Settings(nightStartHour = 1, nightEndHour = 5)
        assertTrue(day.isNightHour(1)); assertFalse(day.isNightHour(5))
        assertFalse(Settings(nightStartHour = 3, nightEndHour = 3).isNightHour(3))
    }

    @Test fun defaultsAreDarkThemeAndNight22to7() {
        val s = Settings()
        assertEquals(Settings.THEME_DARK, s.theme); assertEquals(22, s.nightStartHour); assertEquals(7, s.nightEndHour)
    }

    @Test fun weatherParsing() {
        val o = Json.parseToJsonElement("""{"location":"Berlin","now":{"temp_c":20.6,"conditions":"light rain"},"today":{"high_c":24,"low_c":15}}""").jsonObject
        val w = WeatherParsing.parse(o, 5L)!!
        assertEquals(21, w.tempC); assertEquals("light rain", w.condition); assertEquals(24, w.highC); assertEquals("Berlin", w.location)
        assertNull(WeatherParsing.parse(Json.parseToJsonElement("""{"error":"x"}""").jsonObject, 0))
        assertNull(WeatherParsing.parse(null, 0))
    }

    @Test fun weatherKinds() {
        assertEquals(Kind.RAIN, WeatherParsing.kind("light rain")); assertEquals(Kind.STORM, WeatherParsing.kind("thunderstorm with hail"))
        assertEquals(Kind.PARTLY, WeatherParsing.kind("partly cloudy")); assertEquals(Kind.CLOUDY, WeatherParsing.kind("overcast"))
        assertEquals(Kind.CLEAR, WeatherParsing.kind("clear sky")); assertEquals(Kind.SNOW, WeatherParsing.kind("snow showers"))
        assertEquals(Kind.FOG, WeatherParsing.kind("foggy"))
    }

    @Test fun dominantColorPicksVividHue() {
        val px = IntArray(100) { if (it < 70) 0xFF2060E0.toInt() else 0xFF808080.toInt() }
        val c = DominantColor.fromPixels(px)!!
        assertTrue(((c and 0xFF)) > ((c shr 16) and 0xFF))
        assertNull(DominantColor.fromPixels(IntArray(50) { 0xFF777777.toInt() }))
        assertNull(DominantColor.fromPixels(IntArray(0)))
    }

    @Test fun tailKeepsEndAtWordBoundary() {
        assertEquals("short", tailText(" short ", 50))
        val t = tailText("one two three four five six", 12)
        assertTrue(t.startsWith("…")); assertTrue(t.endsWith("six")); assertNotNull(t)
        assertFalse(t.contains("one"))
    }
}
