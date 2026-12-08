package dev.frizz.tablet

import androidx.compose.ui.graphics.Color
import dev.frizz.tablet.net.Accent
import dev.frizz.tablet.service.Phase
import dev.frizz.tablet.ui.AuroraMood
import dev.frizz.tablet.ui.DarkPalette
import dev.frizz.tablet.ui.DominantColor
import dev.frizz.tablet.ui.FrizzPalette
import dev.frizz.tablet.ui.LightPalette
import dev.frizz.tablet.ui.MoodColors
import dev.frizz.tablet.ui.withHomeAccent
import dev.frizz.tablet.ui.forScreen
import dev.frizz.tablet.ui.screens.accentColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The look must never contain purple, violet, indigo, magenta or pink. */
class ColourPolicyTest {
    private fun hueSat(rgb: Int): Pair<Double, Double> {
        val r = (rgb shr 16) and 0xFF; val g = (rgb shr 8) and 0xFF; val b = rgb and 0xFF
        val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
        if (mx == 0 || mx == mn) return 0.0 to 0.0
        val d = (mx - mn).toDouble()
        var h = when (mx) { r -> ((g - b) / d) % 6; g -> (b - r) / d + 2; else -> (r - g) / d + 4 } * 60
        if (h < 0) h += 360
        return h to d / mx
    }

    private fun purple(c: Color): Boolean {
        val rgb = (c.red * 255).toInt().shl(16) or (c.green * 255).toInt().shl(8) or (c.blue * 255).toInt()
        val (h, s) = hueSat(rgb)
        return s > 0.10 && h in 250.0..345.0
    }

    private fun all(p: FrizzPalette): List<Color> =
        listOf(p.bg, p.text, p.textDim, p.textFaint, p.glass, p.control, p.line, p.shadow, p.accent, p.warn, p.ok, p.danger) +
            p.aurora.values.flatten() + p.orbCore.values + p.orbGlow.values

    @Test fun palettesHaveNoPurple() {
        for (p in listOf(DarkPalette, LightPalette)) all(p).forEach { assertFalse("purple-ish colour $it", purple(it)) }
        assertEquals(AuroraMood.values().size, DarkPalette.aurora.size)
        assertEquals(Phase.values().size, LightPalette.orbCore.size)
    }

    /** Walks every colour slot (packed ULong getters), so a slot added or forgotten later cannot bring Material's purple back. */
    @Test fun everyMaterialSlotHasNoPurple() {
        for (light in listOf(true, false)) {
            val scheme = dev.frizz.tablet.ui.materialScheme(light)
            val getters = scheme.javaClass.methods.filter { it.name.startsWith("get") && it.parameterCount == 0 && it.returnType == java.lang.Long.TYPE }
            assertTrue("only ${getters.size} slots found", getters.size >= 30)
            for (g in getters) {
                val c = Color((g.invoke(scheme) as Long).toULong())
                assertFalse("${g.name} light=$light $c", purple(c))
            }
        }
    }

    @Test fun panelAccentsHaveNoPurple() {
        for (light in listOf(true, false)) for (a in Accent.values()) assertFalse("$a light=$light", purple(accentColor(a, light)))
    }

    @Test fun albumTintNeverPurpleAndAlwaysSubtle() {
        for (rgb in listOf(0x7C5CFF, 0xB8A6FF, 0xE0448F, 0xFF00FF, 0x4B0082, 0x8A2BE2, 0xFF69B4)) {
            val (_, s) = hueSat(DominantColor.subdue(rgb))
            assertTrue("0x${rgb.toString(16)} -> sat $s", s < 0.02)
        }
        val (h, s) = hueSat(DominantColor.subdue(0xFF2200))
        assertTrue(s <= 0.28)
        assertFalse(h in 250.0..345.0)
        val v = maxOf((DominantColor.subdue(0xFFFFFF) shr 16) and 0xFF, 0)
        assertTrue(v <= 0.75 * 255 + 1)
    }

    // ---- adaptive screen: moods and home accents ----

    private fun lum(c: Color): Double {
        fun f(v: Float): Double { val x = v.toDouble(); return if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4) }
        return 0.2126 * f(c.red) + 0.7152 * f(c.green) + 0.0722 * f(c.blue)
    }
    private fun contrast(a: Color, b: Color): Double { val l1 = lum(a); val l2 = lum(b); return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05) }
    private fun hue(c: Color): Pair<Double, Double> = hueSat(((c.red * 255).toInt().shl(16)) or ((c.green * 255).toInt().shl(8)) or (c.blue * 255).toInt())
    /** Purple, violet, indigo, magenta and pink all sit in 245..350 degrees. */
    private fun badHue(c: Color): Boolean { val (h, s) = hue(c); return s > 0.08 && h in 245.0..350.0 }

    private val moods = dev.frizz.tablet.net.Mood.values().toList()

    @Test fun noMoodColourIsPurpleOrPink() {
        for (light in listOf(true, false)) for (m in moods) {
            MoodColors.tint(m, light)?.let { assertFalse("tint $m light=$light $it", badHue(it)) }
            MoodColors.accent(m, light)?.let { assertFalse("accent $m light=$light $it", badHue(it)) }
        }
        assertNull(MoodColors.tint(dev.frizz.tablet.net.Mood.NEUTRAL, true)); assertNull(MoodColors.accent(dev.frizz.tablet.net.Mood.NEUTRAL, false))
    }

    @Test fun everyAccentIsFreeOfPurpleAndPink() {
        for (light in listOf(true, false)) for (a in Accent.values()) assertFalse("$a light=$light", badHue(accentColor(a, light)))
        for (a in dev.frizz.tablet.data.HomeAccent.values()) if (a != dev.frizz.tablet.data.HomeAccent.DEFAULT) {
            assertFalse(a.key, badHue(Color(a.dark))); assertFalse(a.key, badHue(Color(a.light)))
            for (base in listOf(DarkPalette, LightPalette)) {
                val p = base.withHomeAccent(a)
                (listOf(p.accent) + p.aurora.values.flatten() + p.orbCore.values + p.orbGlow.values).forEach { assertFalse("${a.key} $it", badHue(it)) }
                for (g in dev.frizz.tablet.ui.materialScheme(p).let { sc -> sc.javaClass.methods.filter { it.name.startsWith("get") && it.parameterCount == 0 && it.returnType == java.lang.Long.TYPE }.map { it.invoke(sc) as Long } })
                    assertFalse("${a.key} material $g", purple(Color(g.toULong())))
            }
        }
    }

    @Test fun textStaysReadableOnTheStrongestMoodBackground() {
        for (p in listOf(DarkPalette, LightPalette)) for (m in moods) {
            val tint = MoodColors.tint(m, p.isLight) ?: continue
            val bg = MoodColors.worstBackground(p.bg, tint, p.isLight, p.auroraAlpha)
            assertTrue("text on $m light=${p.isLight}: ${contrast(p.text, bg)}", contrast(p.text, bg) >= 7.0)
            assertTrue("dim text on $m light=${p.isLight}: ${contrast(p.textDim, bg)}", contrast(p.textDim, bg) >= 4.5)
            // the hero caption and header marks use the mood accent straight on that background
            val acc = MoodColors.accent(m, p.isLight)!!
            assertTrue("accent on $m bg light=${p.isLight}: ${contrast(acc, bg)}", contrast(acc, bg) >= 4.5)
            assertTrue("accent on card $m light=${p.isLight}: ${contrast(acc, p.glass)}", contrast(acc, p.glass) >= 4.5)
        }
    }

    @Test fun panelAccentTextIsReadableOnCards() {
        for (p in listOf(DarkPalette, LightPalette)) for (a in Accent.values()) {
            val c = accentColor(a, p.isLight)
            assertTrue("$a light=${p.isLight}: ${contrast(c, p.glass)}", contrast(c, p.glass) >= 4.5)
            assertTrue("$a on bg light=${p.isLight}: ${contrast(c, p.bg)}", contrast(c, p.bg) >= 4.5)
        }
    }

    @Test fun baseTextContrastInBothThemes() {
        for (p in listOf(DarkPalette, LightPalette)) {
            assertTrue(contrast(p.text, p.bg) >= 12); assertTrue(contrast(p.text, p.glass) >= 12)
            assertTrue(contrast(p.textDim, p.bg) >= 5.0); assertTrue(contrast(p.textDim, p.glass) >= 5.0)
            assertTrue(contrast(p.textDim, p.control) >= 4.5)       // compare options and table rows
        }
    }

    @Test fun everyThemeColourAndMoodTintsTheWholeAppAndStaysReadable() {
        for (base in listOf(DarkPalette, LightPalette)) for (a in dev.frizz.tablet.data.HomeAccent.values()) for (m in moods) {
            val p = base.forScreen(a, m)
            val what = "${a.key} $m light=${base.isLight}"
            val plain = a == dev.frizz.tablet.data.HomeAccent.DEFAULT && m == dev.frizz.tablet.net.Mood.NEUTRAL
            assertEquals(what, plain, p.bg == base.bg)
            assertEquals(what, base.text, p.text); assertEquals(what, base.danger, p.danger)
            all(p).forEach { assertFalse("$what $it", badHue(it)) }
            for (surface in listOf(p.bg, p.glass, p.control)) {
                assertTrue("$what text", contrast(p.text, surface) >= 7.0)
                assertTrue("$what dim ${contrast(p.textDim, surface)}", contrast(p.textDim, surface) >= 4.5)
            }
            if (!plain) for (surface in listOf(p.bg, p.glass))
                assertTrue("$what accent ${contrast(p.accent, surface)}", contrast(p.accent, surface) >= 4.5)
            MoodColors.tint(m, base.isLight)?.let { tint ->
                val bg = MoodColors.worstBackground(p.bg, tint, base.isLight, base.auroraAlpha)
                assertTrue("$what dim on aurora ${contrast(p.textDim, bg)}", contrast(p.textDim, bg) >= 4.5)
            }
        }
    }
}
