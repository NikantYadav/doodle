package dev.frizz.tablet

import androidx.compose.ui.graphics.Color
import dev.frizz.tablet.net.Accent
import dev.frizz.tablet.service.Phase
import dev.frizz.tablet.ui.AuroraMood
import dev.frizz.tablet.ui.DarkPalette
import dev.frizz.tablet.ui.DominantColor
import dev.frizz.tablet.ui.FrizzPalette
import dev.frizz.tablet.ui.LightPalette
import dev.frizz.tablet.ui.screens.accentColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
