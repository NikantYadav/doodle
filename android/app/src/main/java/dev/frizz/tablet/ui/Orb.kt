package dev.frizz.tablet.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.frizz.tablet.service.Phase

/** Animated orb reflecting the assistant phase. */
@Composable
fun Orb(phase: Phase, micLevel: Float, dim: Boolean, size: Dp = 260.dp, modifier: Modifier = Modifier) {
    val inf = rememberInfiniteTransition(label = "orb")
    val breathe by inf.animateFloat(
        0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing), RepeatMode.Reverse), label = "breathe"
    )
    val fast by inf.animateFloat(
        0f, 1f, infiniteRepeatable(tween(520, easing = LinearEasing), RepeatMode.Reverse), label = "fast"
    )
    val spin by inf.animateFloat(
        0f, 360f, infiniteRepeatable(tween(1400, easing = LinearEasing)), label = "spin"
    )
    val level by animateFloatAsState(micLevel, tween(90), label = "level")

    val (core, glow) = when (phase) {
        Phase.IDLE -> FrizzColors.Violet to FrizzColors.Violet
        Phase.CONNECTING -> FrizzColors.Amber to FrizzColors.Amber
        Phase.LISTENING -> FrizzColors.Green to FrizzColors.Cyan
        Phase.THINKING -> FrizzColors.Amber to FrizzColors.Violet
        Phase.SPEAKING -> FrizzColors.Cyan to FrizzColors.Violet
        Phase.ERROR -> FrizzColors.Red to FrizzColors.Red
    }
    val scale = when (phase) {
        Phase.IDLE -> 0.62f + 0.04f * breathe
        Phase.CONNECTING -> 0.66f + 0.04f * fast
        Phase.LISTENING -> 0.68f + 0.22f * level + 0.02f * breathe
        Phase.THINKING -> 0.64f + 0.03f * fast
        Phase.SPEAKING -> 0.7f + 0.12f * fast
        Phase.ERROR -> 0.66f
    }
    val alpha = if (dim) 0.35f else 1f

    Box(modifier.size(size)) {
        Canvas(Modifier.size(size)) {
            val c = Offset(this.size.width / 2, this.size.height / 2)
            val r = this.size.minDimension / 2
            // outer glow
            drawCircle(
                Brush.radialGradient(listOf(glow.copy(alpha = 0.35f * alpha), Color.Transparent), c, r),
                radius = r, center = c,
            )
            // core
            val cr = r * scale
            drawCircle(
                Brush.radialGradient(
                    listOf(Color.White.copy(alpha = 0.9f * alpha), core.copy(alpha = 0.85f * alpha), glow.copy(alpha = 0.15f * alpha)),
                    c, cr,
                ),
                radius = cr, center = c,
            )
            if (phase == Phase.THINKING || phase == Phase.CONNECTING) {
                val sw = r * 0.06f
                val rr = r * 0.88f
                drawArc(
                    color = core.copy(alpha = alpha), startAngle = spin, sweepAngle = 100f, useCenter = false,
                    topLeft = Offset(c.x - rr, c.y - rr), size = Size(rr * 2, rr * 2),
                    style = Stroke(sw, cap = StrokeCap.Round),
                )
            }
        }
    }
}
