package dev.frizz.tablet.ui

import androidx.compose.ui.graphics.Color
import dev.frizz.tablet.net.Mood

/**
 * Colours of the answer moods. [tint] colours the background, the orb and the aurora; [accent] is for small text and marks on
 * the quiet card surface (it keeps >= 4.5:1 there, see ColourPolicyTest). No purple, violet, indigo, magenta or pink.
 */
object MoodColors {
    /** Strength of the background tint relative to the normal aurora (it is still faint: text contrast is never reduced). */
    fun boost(light: Boolean) = if (light) 1.05f else 1.5f

    fun tint(m: Mood, light: Boolean): Color? = when (m) {
        Mood.NEUTRAL -> null
        Mood.WARM -> if (light) Color(0xFFE0A03C) else Color(0xFFE0894A)
        Mood.COOL -> if (light) Color(0xFF5B97D6) else Color(0xFF5B97D6)
        Mood.FRESH -> if (light) Color(0xFF4DBF7A) else Color(0xFF4DBF7A)
        Mood.SUNNY -> if (light) Color(0xFFEBB82A) else Color(0xFFF0C23C)
        Mood.CALM -> if (light) Color(0xFF3CB5A8) else Color(0xFF3CB5A8)
        Mood.ALERT -> if (light) Color(0xFFE8681E) else Color(0xFFE8574D)
    }

    fun accent(m: Mood, light: Boolean): Color? = when (m) {
        Mood.NEUTRAL -> null
        Mood.WARM -> if (light) Color(0xFF86400C) else Color(0xFFE89A5E)
        Mood.COOL -> if (light) Color(0xFF24598C) else Color(0xFF7FB0E6)
        Mood.FRESH -> if (light) Color(0xFF15693F) else Color(0xFF5CCB88)
        Mood.SUNNY -> if (light) Color(0xFF7F5A00) else Color(0xFFF2CB5A)
        Mood.CALM -> if (light) Color(0xFF14665D) else Color(0xFF4CC4B6)
        Mood.ALERT -> if (light) Color(0xFF931F18) else Color(0xFFF07A70)
    }

    /** What the background looks like at the strongest point of the aurora: the colour text has to be readable on. */
    fun worstBackground(bg: Color, tint: Color, light: Boolean, auroraAlpha: Float): Color {
        val shown = if (light) lerpColor(tint, Color.White, 0.2f) else tint
        return lerpColor(bg, shown, (auroraAlpha * boost(light)).coerceAtMost(1f))
    }
}
