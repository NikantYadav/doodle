package dev.frizz.tablet.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import dev.frizz.tablet.service.Phase
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

fun moodOf(phase: Phase) = when (phase) {
    Phase.IDLE -> AuroraMood.IDLE
    Phase.CONNECTING, Phase.LISTENING -> AuroraMood.LISTENING
    Phase.THINKING -> AuroraMood.THINKING
    Phase.SPEAKING -> AuroraMood.SPEAKING
    Phase.ERROR -> AuroraMood.ERROR
}

/**
 * Slow "aurora": three huge soft radial blobs drifting over the base colour. Driven at ~15 fps (the motion is so slow that
 * more is invisible) and only invalidates DRAW, never composition. [animate]=false freezes it (screen-off friendly).
 */
@Composable
fun AuroraBackground(mood: AuroraMood, tint: Color?, animate: Boolean, modifier: Modifier = Modifier, moodTint: Color? = null) {
    val pal = LocalPalette.current
    val cols = pal.aurora.getValue(mood)
    // An answer mood (never while the screen shows an error) wins over the album tint and recolours the whole aurora.
    val shown = moodTint?.let { if (pal.isLight) lerpColor(it, Color.White, 0.2f) else it }
    val c0 by animateColorAsState(shown ?: tint?.let { if (pal.isLight) lerpColor(it, Color.White, 0.55f) else it } ?: cols[0], tween(1800), label = "a0")
    val c1 by animateColorAsState(shown?.let { lerpColor(it, pal.bg, 0.35f) } ?: cols[1], tween(1800), label = "a1")
    val c2 by animateColorAsState(shown?.let { lerpColor(it, pal.bg, 0.15f) } ?: cols[2], tween(1800), label = "a2")
    val alpha by animateFloatAsState(if (shown != null) (pal.auroraAlpha * MoodColors.boost(pal.isLight)).coerceAtMost(1f) else pal.auroraAlpha, tween(1800), label = "aa")
    var t by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animate) {
        while (animate) { delay(66); t += 0.066f / 45f } // one full cycle ~45 s
    }
    val twoPi = 6.2831855f
    Box(
        modifier.fillMaxSize().drawBehind {
            drawRect(pal.bg)
            val w = size.width; val h = size.height
            val r = max(w, h) * 0.62f
            val a = alpha
            fun blob(c: Color, cx: Float, cy: Float, rad: Float) {
                translate(cx, cy) {
                    drawCircle(Brush.radialGradient(listOf(c.copy(alpha = a), c.copy(alpha = a * 0.35f), Color.Transparent), Offset.Zero, rad), rad, Offset.Zero)
                }
            }
            blob(c0, w * (0.30f + 0.18f * sin(twoPi * t)), h * (0.35f + 0.16f * cos(twoPi * t * 1f + 1f)), r)
            blob(c1, w * (0.75f + 0.14f * cos(twoPi * t * 2f)), h * (0.70f + 0.14f * sin(twoPi * t * 2f + 2f)), r * 0.9f)
            blob(c2, w * (0.55f + 0.20f * sin(twoPi * t * 3f + 4f)), h * (0.15f + 0.12f * cos(twoPi * t * 1f + 3f)), r * 0.75f)
        },
    )
}

fun lerpColor(a: Color, b: Color, f: Float) = Color(
    a.red + (b.red - a.red) * f, a.green + (b.green - a.green) * f, a.blue + (b.blue - a.blue) * f, a.alpha + (b.alpha - a.alpha) * f,
)
