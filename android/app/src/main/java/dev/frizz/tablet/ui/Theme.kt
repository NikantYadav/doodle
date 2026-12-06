package dev.frizz.tablet.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.frizz.tablet.R
import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.service.Phase

/** Spacing scale (dp) used everywhere. */
object Sp {
    val xs = 4.dp
    val s = 8.dp
    val m = 16.dp
    val l = 24.dp
    val xl = 40.dp
    val xxl = 64.dp
}

/** Manrope (OFL, variable font, res/font/manrope.ttf): one file, every weight. API 26+ supports variable axes. */
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
val Manrope: FontFamily = FontFamily(
    listOf(200, 300, 400, 500, 600, 700, 800).map { w ->
        Font(R.font.manrope, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
    }
)

/** Colours that differ between the dark and the light theme. */
@Immutable
class FrizzPalette(
    val isLight: Boolean,
    val bg: Color,
    val text: Color,
    val textDim: Color,
    val textFaint: Color,
    /** Frosted-glass card fill / border / shadow tint. */
    val glass: Color,
    val glassBorder: Color,
    val shadow: Color,
    val aurora: Map<AuroraMood, List<Color>>,
    val auroraAlpha: Float,
    val orbCore: Map<Phase, Color>,
    val orbGlow: Map<Phase, Color>,
    val accent: Color,
    val warn: Color,
    val ok: Color,
    val danger: Color,
)

enum class AuroraMood { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

private fun aurora(vararg c: Long) = c.map { Color(it) }

val DarkPalette = FrizzPalette(
    isLight = false,
    bg = Color(0xFF05060A),
    text = Color(0xFFF4F5FA),
    textDim = Color(0xFF9AA0B8),
    textFaint = Color(0xFF5E647C),
    glass = Color(0x14FFFFFF),
    glassBorder = Color(0x1FFFFFFF),
    shadow = Color(0xFF000000),
    aurora = mapOf(
        AuroraMood.IDLE to aurora(0xFF3B4CCA, 0xFF2A7BD8, 0xFF5B3FD0),
        AuroraMood.LISTENING to aurora(0xFF12B5C9, 0xFF1FA39A, 0xFF2B7FD8),
        AuroraMood.THINKING to aurora(0xFF7B4BEA, 0xFF9B3FD0, 0xFF4C58DE),
        AuroraMood.SPEAKING to aurora(0xFFE0448F, 0xFFF08A3C, 0xFFB43FD0),
        AuroraMood.ERROR to aurora(0xFFD6384C, 0xFF9C2A46, 0xFFE0643C),
    ),
    auroraAlpha = 0.34f,
    orbCore = mapOf(
        Phase.IDLE to Color(0xFF6C7BFF), Phase.CONNECTING to Color(0xFF8E9BFF), Phase.LISTENING to Color(0xFF3DDCFF),
        Phase.THINKING to Color(0xFFA27BFF), Phase.SPEAKING to Color(0xFFFF6FB0), Phase.ERROR to Color(0xFFFF5C6C),
    ),
    orbGlow = mapOf(
        Phase.IDLE to Color(0xFF3B4CCA), Phase.CONNECTING to Color(0xFF5B6BE0), Phase.LISTENING to Color(0xFF12B5C9),
        Phase.THINKING to Color(0xFF7B4BEA), Phase.SPEAKING to Color(0xFFF08A3C), Phase.ERROR to Color(0xFFD6384C),
    ),
    accent = Color(0xFF8E9BFF), warn = Color(0xFFFFB454), ok = Color(0xFF45E3A0), danger = Color(0xFFFF5C6C),
)

val LightPalette = FrizzPalette(
    isLight = true,
    bg = Color(0xFFF7F2EA),
    text = Color(0xFF1C1B22),
    textDim = Color(0xFF5E5C6B),
    textFaint = Color(0xFF9A97A6),
    glass = Color(0xA8FFFFFF),
    glassBorder = Color(0xCCFFFFFF),
    shadow = Color(0xFF5A4A3A),
    aurora = mapOf(
        AuroraMood.IDLE to aurora(0xFFB8C4FF, 0xFFAADCF5, 0xFFD3BCFA),
        AuroraMood.LISTENING to aurora(0xFF9FE6EE, 0xFFA8EBD3, 0xFFB5D3FA),
        AuroraMood.THINKING to aurora(0xFFCDB8FF, 0xFFE3B5F5, 0xFFB5BFFA),
        AuroraMood.SPEAKING to aurora(0xFFFFB3D1, 0xFFFFD0A0, 0xFFE8B8F5),
        AuroraMood.ERROR to aurora(0xFFFFB0B8, 0xFFFFC9A8, 0xFFF5B0C8),
    ),
    auroraAlpha = 0.75f,
    orbCore = mapOf(
        Phase.IDLE to Color(0xFF5A6BF0), Phase.CONNECTING to Color(0xFF7480F0), Phase.LISTENING to Color(0xFF0FA8C4),
        Phase.THINKING to Color(0xFF8656F0), Phase.SPEAKING to Color(0xFFE8458F), Phase.ERROR to Color(0xFFE0394D),
    ),
    orbGlow = mapOf(
        Phase.IDLE to Color(0xFF8E9BFF), Phase.CONNECTING to Color(0xFF9AA5FF), Phase.LISTENING to Color(0xFF5CD6E6),
        Phase.THINKING to Color(0xFFB394FF), Phase.SPEAKING to Color(0xFFFFA05C), Phase.ERROR to Color(0xFFFF8A94),
    ),
    accent = Color(0xFF4F5FE0), warn = Color(0xFFC77A10), ok = Color(0xFF1E9E6A), danger = Color(0xFFD02F44),
)

/** Night palette: deep black with dim amber-red, never bright. */
val NightInk = Color(0xFFB5472B)

val LocalPalette = staticCompositionLocalOf { DarkPalette }

/** Back-compat accessor used by non-themed spots (settings accents). */
object FrizzColors {
    val Violet = Color(0xFF7C5CFF)
    val Cyan = Color(0xFF3DDCFF)
    val Green = Color(0xFF45E3A0)
    val Amber = Color(0xFFFFB454)
    val Red = Color(0xFFFF5C6C)
}

@Composable
fun resolveLight(theme: String): Boolean = when (theme) {
    Settings.THEME_LIGHT -> true
    Settings.THEME_SYSTEM -> !isSystemInDarkTheme()
    else -> false
}

private fun typography(): Typography {
    val base = Typography()
    fun TextStyle.m() = copy(fontFamily = Manrope)
    return Typography(
        displayLarge = base.displayLarge.m(), displayMedium = base.displayMedium.m(), displaySmall = base.displaySmall.m(),
        headlineLarge = base.headlineLarge.m(), headlineMedium = base.headlineMedium.m(), headlineSmall = base.headlineSmall.m(),
        titleLarge = base.titleLarge.m(), titleMedium = base.titleMedium.m(), titleSmall = base.titleSmall.m(),
        bodyLarge = base.bodyLarge.m(), bodyMedium = base.bodyMedium.m(), bodySmall = base.bodySmall.m(),
        labelLarge = base.labelLarge.m(), labelMedium = base.labelMedium.m(), labelSmall = base.labelSmall.m(),
    )
}

@Composable
fun FrizzTheme(theme: String = Settings.THEME_DARK, content: @Composable () -> Unit) {
    val light = resolveLight(theme)
    val p = if (light) LightPalette else DarkPalette
    val scheme = if (light) lightColorScheme(
        primary = p.accent, secondary = Color(0xFF0FA8C4), background = p.bg, surface = Color(0xFFFFFFFF),
        onBackground = p.text, onSurface = p.text, surfaceVariant = Color(0xFFEDE7DE), onSurfaceVariant = p.textDim,
        outline = Color(0xFFC9C3B8),
    ) else darkColorScheme(
        primary = p.accent, secondary = FrizzColors.Cyan, background = p.bg, surface = Color(0xFF12141C),
        onBackground = p.text, onSurface = p.text, surfaceVariant = Color(0xFF1B1E2A), onSurfaceVariant = p.textDim,
        outline = Color(0xFF3A3F55),
    )
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme, typography = typography()) {
            CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides p.text, content = content)
        }
    }
}
