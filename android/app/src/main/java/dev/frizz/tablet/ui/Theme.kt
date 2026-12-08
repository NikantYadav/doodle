package dev.frizz.tablet.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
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
import dev.frizz.tablet.data.HomeAccent
import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.net.Mood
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

/** Colours that differ between the dark and the light theme. No purple, violet, indigo, magenta or pink anywhere. */
@Immutable
data class FrizzPalette(
    val isLight: Boolean,
    val bg: Color,
    val text: Color,
    val textDim: Color,
    val textFaint: Color,
    /** Quiet solid card surface (no border, no glass). */
    val glass: Color,
    /** Solid soft fill for controls, tracks and chips. */
    val control: Color,
    /** Solid hairline for dividers. */
    val line: Color,
    val shadow: Color,
    /** One hue per mood, three tonal steps of that hue (faint, slow background). */
    val aurora: Map<AuroraMood, List<Color>>,
    val auroraAlpha: Float,
    /** Orb: one hue per state. */
    val orbCore: Map<Phase, Color>,
    val orbGlow: Map<Phase, Color>,
    val accent: Color,
    val warn: Color,
    val ok: Color,
    val danger: Color,
)

enum class AuroraMood { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

private fun tones(base: Long, dark: Long, light: Long) = listOf(Color(base), Color(dark), Color(light))

val DarkPalette = FrizzPalette(
    isLight = false,
    bg = Color(0xFF0D0F10),
    text = Color(0xFFF1F3F2),
    textDim = Color(0xFFA0A8A7),
    textFaint = Color(0xFF626A69),
    glass = Color(0xFF171B1C),
    control = Color(0xFF252A2B),
    line = Color(0xFF2A2F30),
    shadow = Color(0xFF000000),
    aurora = mapOf(
        AuroraMood.IDLE to tones(0xFF3A4443, 0xFF2C3534, 0xFF424C4B),
        AuroraMood.LISTENING to tones(0xFF1E8E83, 0xFF17706A, 0xFF29A396),
        AuroraMood.THINKING to tones(0xFF51657A, 0xFF425366, 0xFF5E7389),
        AuroraMood.SPEAKING to tones(0xFFB57C28, 0xFF946420, 0xFFC98C34),
        AuroraMood.ERROR to tones(0xFFB5413A, 0xFF8F322D, 0xFFC4504A),
    ),
    auroraAlpha = 0.16f,
    orbCore = mapOf(
        Phase.IDLE to Color(0xFF8C9796), Phase.CONNECTING to Color(0xFF6FA8A0), Phase.LISTENING to Color(0xFF34B8A8),
        Phase.THINKING to Color(0xFF8197AD), Phase.SPEAKING to Color(0xFFDDA140), Phase.ERROR to Color(0xFFE0564E),
    ),
    orbGlow = mapOf(
        Phase.IDLE to Color(0xFF55605F), Phase.CONNECTING to Color(0xFF3F7A72), Phase.LISTENING to Color(0xFF1B7F74),
        Phase.THINKING to Color(0xFF55697E), Phase.SPEAKING to Color(0xFF9A6A1E), Phase.ERROR to Color(0xFF9E3630),
    ),
    accent = Color(0xFF45C2AE), warn = Color(0xFFE0A540), ok = Color(0xFF4CBF86), danger = Color(0xFFEA5F57),
)

val LightPalette = FrizzPalette(
    isLight = true,
    bg = Color(0xFFF1F3F2),
    text = Color(0xFF151818),
    textDim = Color(0xFF4B5554),
    textFaint = Color(0xFF8E9897),
    glass = Color(0xFFFFFFFF),
    control = Color(0xFFE3E7E6),
    line = Color(0xFFD5DAD9),
    shadow = Color(0xFF2B3534),
    aurora = mapOf(
        AuroraMood.IDLE to tones(0xFFD2D9D8, 0xFFDDE2E1, 0xFFC9D1D0),
        AuroraMood.LISTENING to tones(0xFFA6DDD5, 0xFFB8E6DF, 0xFF98D4CB),
        AuroraMood.THINKING to tones(0xFFC0CCD8, 0xFFCDD7E1, 0xFFB3C1CF),
        AuroraMood.SPEAKING to tones(0xFFF0D3A0, 0xFFF4DDB5, 0xFFE8C98C),
        AuroraMood.ERROR to tones(0xFFF0BDB8, 0xFFF4CCC8, 0xFFE8AFA9),
    ),
    auroraAlpha = 0.45f,
    orbCore = mapOf(
        Phase.IDLE to Color(0xFF7D8887), Phase.CONNECTING to Color(0xFF4F9A90), Phase.LISTENING to Color(0xFF14998A),
        Phase.THINKING to Color(0xFF65809B), Phase.SPEAKING to Color(0xFFCB8A1E), Phase.ERROR to Color(0xFFD0392F),
    ),
    orbGlow = mapOf(
        Phase.IDLE to Color(0xFFA8B2B1), Phase.CONNECTING to Color(0xFF8CC4BB), Phase.LISTENING to Color(0xFF6CC9BC),
        Phase.THINKING to Color(0xFF9DB1C5), Phase.SPEAKING to Color(0xFFE5B462), Phase.ERROR to Color(0xFFE88A83),
    ),
    accent = Color(0xFF0C7A6C), warn = Color(0xFF9A6200), ok = Color(0xFF1A8A5A), danger = Color(0xFFC72E26),
)

val LocalPalette = staticCompositionLocalOf { DarkPalette }

/** Back-compat accessor used by non-themed spots (settings accents). */
object FrizzColors {
    val Teal = Color(0xFF45C2AE)
    val Green = Color(0xFF4CBF86)
    val Amber = Color(0xFFE0A540)
    val Red = Color(0xFFEA5F57)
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

/**
 * The whole palette in one colour: background, cards, controls, lines, the aurora and the orb lean toward [seed], marks and
 * buttons use [mark]. Main text, error, warning and ok colours never change, dim text gets stronger, and the tint is weak enough to keep text readable
 * (see ColourPolicyTest).
 */
fun FrizzPalette.themed(seed: Color, mark: Color): FrizzPalette {
    fun mix(c: Color, dark: Float, light: Float) = lerpColor(c, seed, if (isLight) light else dark)
    val soft = lerpColor(seed, if (isLight) Color.White else bg, if (isLight) 0.55f else 0.35f)
    return copy(
        bg = mix(bg, 0.09f, 0.08f),
        glass = mix(glass, 0.10f, 0.05f),
        control = mix(control, 0.12f, 0.07f),
        line = mix(line, 0.24f, 0.20f),
        accent = mark,
        textDim = lerpColor(textDim, text, 0.35f),      // a tinted surface needs stronger dim text to read the same
        aurora = aurora.mapValues { (m, c) -> if (m == AuroraMood.ERROR) c else listOf(soft, lerpColor(soft, bg, 0.3f), lerpColor(soft, Color.White, 0.15f)) },
        orbCore = orbCore.mapValues { (ph, c) -> if (ph == Phase.ERROR) c else lerpColor(c, seed, 0.85f) },
        orbGlow = orbGlow.mapValues { (ph, c) -> if (ph == Phase.ERROR) c else lerpColor(seed, bg, 0.4f) },
    )
}

/** The user's theme colour (set_home accent). */
fun FrizzPalette.withHomeAccent(a: HomeAccent): FrizzPalette {
    if (a == HomeAccent.DEFAULT) return this
    val c = Color(if (isLight) a.light else a.dark)
    // marks sit on tinted surfaces as small text: pulled toward the text colour so they stay readable there
    return themed(c, lerpColor(c, text, 0.18f))
}

/** What the app looks like now: an answer's mood wins while it is on screen, else the user's theme colour. */
fun FrizzPalette.forScreen(accent: HomeAccent, mood: Mood): FrizzPalette {
    val tint = MoodColors.tint(mood, isLight) ?: return withHomeAccent(accent)
    return themed(tint, MoodColors.accent(mood, isLight)!!)
}

@Composable
private fun eased(c: Color): Color = animateColorAsState(c, tween(900), label = "theme").value

@Composable
fun FrizzTheme(theme: String = Settings.THEME_DARK, accent: HomeAccent = HomeAccent.DEFAULT, mood: Mood = Mood.NEUTRAL, content: @Composable () -> Unit) {
    val light = resolveLight(theme)
    val target = (if (light) LightPalette else DarkPalette).forScreen(accent, mood)
    // Only the surfaces are eased here; the aurora and the orb ease their own colours.
    val p = target.copy(bg = eased(target.bg), glass = eased(target.glass), control = eased(target.control), line = eased(target.line), accent = eased(target.accent))
    val scheme = materialScheme(p)
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme, typography = typography()) {
            CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides p.text, content = content)
        }
    }
}

/** Every Material slot is set here: any slot left out falls back to Material's own purple baseline (buttons, switches, sliders). */
fun materialScheme(light: Boolean) = materialScheme(if (light) LightPalette else DarkPalette)

fun materialScheme(p: FrizzPalette): androidx.compose.material3.ColorScheme {
    val light = p.isLight
    val on = if (light) Color.White else Color(0xFF0B1513)
    val second = if (light) Color(0xFF557089) else Color(0xFF8197AD)
    // follows the theme colour: chips, containers and switches are tinted with the accent
    val soft = lerpColor(p.control, p.accent, if (light) 0.08f else 0.06f)
    val base = if (light) lightColorScheme() else darkColorScheme()
    return base.copy(
        primary = p.accent, onPrimary = on, primaryContainer = soft, onPrimaryContainer = p.text, inversePrimary = p.accent,
        secondary = second, onSecondary = on, secondaryContainer = soft, onSecondaryContainer = p.text,
        tertiary = second, onTertiary = on, tertiaryContainer = soft, onTertiaryContainer = p.text,
        background = p.bg, onBackground = p.text, surface = p.glass, onSurface = p.text,
        surfaceVariant = p.control, onSurfaceVariant = p.textDim, surfaceTint = p.accent,
        inverseSurface = p.text, inverseOnSurface = p.bg,
        error = p.danger, onError = on, errorContainer = soft, onErrorContainer = p.danger,
        outline = p.line, outlineVariant = p.line, scrim = Color.Black,
        surfaceBright = p.glass, surfaceDim = p.bg, surfaceContainerLowest = p.bg, surfaceContainerLow = p.glass,
        surfaceContainer = p.glass, surfaceContainerHigh = p.glass, surfaceContainerHighest = soft,
        primaryFixed = soft, primaryFixedDim = soft, onPrimaryFixed = p.text, onPrimaryFixedVariant = p.textDim,
        secondaryFixed = soft, secondaryFixedDim = soft, onSecondaryFixed = p.text, onSecondaryFixedVariant = p.textDim,
        tertiaryFixed = soft, tertiaryFixedDim = soft, onTertiaryFixed = p.text, onTertiaryFixedVariant = p.textDim,
    )
}
