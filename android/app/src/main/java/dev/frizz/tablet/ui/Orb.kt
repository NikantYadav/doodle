package dev.frizz.tablet.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.frizz.tablet.service.AssistantState
import dev.frizz.tablet.service.Phase
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val N = 44

/** Mutable per-orb animation state, allocated once; updated in the frame loop, read in the draw phase. */
private class OrbSim {
    var time = 0f
    var level = 0f
    var spin = 0f
    val cosT = FloatArray(N) { cos(2 * PI * it / N).toFloat() }
    val sinT = FloatArray(N) { sin(2 * PI * it / N).toFloat() }
    val px = FloatArray(N)
    val py = FloatArray(N)
    val path = Path()
    val back = Path()
}

/**
 * Fluid, glowing, audio-reactive blob. Mic RMS drives it while LISTENING, output RMS while SPEAKING, a synthetic
 * pulse while THINKING. ~30 fps frame loop (only runs when [animate]); per frame it only rebuilds two preallocated
 * Paths in place and draws pre-built brushes: no allocations.
 */
@Composable
fun Orb(
    phase: Phase,
    size: Dp,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
    /** Mood colour: pulls the orb toward it (never in the error state). */
    tint: Color? = null,
    micLevel: StateFlow<Float> = AssistantState.micLevel,
    outLevel: StateFlow<Float> = AssistantState.outLevel,
) {
    val pal = LocalPalette.current
    val mood = tint?.takeIf { phase != Phase.ERROR }
    val core by animateColorAsState(pal.orbCore.getValue(phase).let { if (mood != null) lerpColor(it, mood, 0.8f) else it }, tween(700), label = "core")
    val glow by animateColorAsState(pal.orbGlow.getValue(phase).let { if (mood != null) lerpColor(it, mood, 0.7f) else it }, tween(700), label = "glow")
    val sim = remember { OrbSim() }
    var frame by remember { mutableLongStateOf(0L) }
    val phaseNow by rememberUpdatedState(phase)

    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        var last = 0L
        while (true) {
            androidx.compose.runtime.withFrameNanos { n ->
                if (last == 0L) last = n
                val dt = n - last
                if (dt >= 32_000_000L) {
                    last = n
                    val d = dt / 1e9f
                    sim.time += d
                    val ph = phaseNow
                    val target = when (ph) {
                        Phase.LISTENING -> 0.10f + micLevel.value * 0.9f
                        Phase.SPEAKING -> 0.12f + outLevel.value * 0.9f
                        Phase.THINKING -> 0.22f + 0.12f * sin(sim.time * 4.2f)
                        Phase.CONNECTING -> 0.18f + 0.10f * sin(sim.time * 6f)
                        Phase.ERROR -> 0.08f
                        Phase.IDLE -> 0.05f + 0.04f * sin(sim.time * 1.1f)
                    }
                    val k = if (target > sim.level) 0.45f else 0.14f // fast attack, slow release
                    sim.level += (target - sim.level) * k
                    sim.spin = (sim.spin + d * (if (ph == Phase.THINKING || ph == Phase.CONNECTING) 260f else 40f)) % 360f
                    frame++
                }
            }
        }
    }

    Box(modifier.size(size)) {
        Canvas(
            Modifier.size(size).drawWithCache {
                val c = Offset(this.size.width / 2, this.size.height / 2)
                val r = this.size.minDimension / 2
                val glowA = if (pal.isLight) 0.22f else 0.16f
                val glowBrush = Brush.radialGradient(
                    listOf(glow.copy(alpha = glowA), glow.copy(alpha = glowA * 0.35f), Color.Transparent), c, r,
                )
                // one hue per state, soft shading only: a slightly lighter centre toward the top-left, a slightly deeper edge
                val body = Brush.radialGradient(
                    0f to lerpColor(core, Color.White, 0.10f),
                    1f to lerpColor(core, glow, 0.35f),
                    center = Offset(c.x - r * 0.10f, c.y - r * 0.12f), radius = r * 0.62f,
                )
                val backBrush = Brush.radialGradient(
                    listOf(glow.copy(alpha = 0.30f), core.copy(alpha = 0.12f)), c, r * 0.7f,
                )
                val arcStroke = Stroke(r * 0.035f, cap = StrokeCap.Round)
                val arcColor = core.copy(alpha = 0.9f)
                val arcSize = Size(r * 1.7f, r * 1.7f)
                val arcTl = Offset(c.x - r * 0.85f, c.y - r * 0.85f)
                onDrawBehind {
                    frame // subscribe: invalidates draw only
                    val lv = sim.level
                    val t = sim.time
                    val ph = phaseNow
                    // soft glow, breathes with level
                    scale(0.78f + 0.32f * lv, c) { drawCircle(glowBrush, r, c) }
                    // blob geometry
                    val amp = 0.045f + 0.17f * lv
                    val baseBack = r * (0.62f + 0.12f * lv)
                    val baseMain = r * (0.52f + 0.08f * lv)
                    buildBlob(sim, sim.back, c.x, c.y, baseBack, amp * 1.3f, t * 0.8f + 1.7f, 1.35f)
                    drawPath(sim.back, backBrush)
                    buildBlob(sim, sim.path, c.x, c.y, baseMain, amp, t, 1f)
                    drawPath(sim.path, body)
                    if (ph == Phase.THINKING || ph == Phase.CONNECTING) {
                        drawArc(arcColor, sim.spin, 110f, false, arcTl, arcSize, style = arcStroke)
                        drawArc(arcColor.copy(alpha = 0.4f), sim.spin + 180f, 60f, false, arcTl, arcSize, style = arcStroke)
                    }
                }
            },
        ) {}
    }
}

private fun buildBlob(s: OrbSim, p: Path, cx: Float, cy: Float, base: Float, amp: Float, t: Float, speed: Float) {
    for (i in 0 until N) {
        val th = 2f * PI.toFloat() * i / N
        val w = 0.5f * sin(3f * th + t * 1.3f * speed) + 0.32f * sin(5f * th - t * 1.9f * speed + 1.3f) + 0.4f * sin(2f * th + t * 0.7f * speed + 0.6f)
        val rr = base * (1f + amp * w)
        s.px[i] = cx + s.cosT[i] * rr
        s.py[i] = cy + s.sinT[i] * rr
    }
    p.reset()
    p.moveTo((s.px[N - 1] + s.px[0]) / 2, (s.py[N - 1] + s.py[0]) / 2)
    for (i in 0 until N) {
        val j = (i + 1) % N
        p.quadraticTo(s.px[i], s.py[i], (s.px[i] + s.px[j]) / 2, (s.py[i] + s.py[j]) / 2)
    }
    p.close()
}
