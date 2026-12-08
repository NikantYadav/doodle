package dev.frizz.tablet.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.frizz.tablet.net.WeatherParsing.Kind
import kotlin.math.cos
import kotlin.math.sin

private fun DrawScope.cloud(x: Float, y: Float, w: Float, color: Color) {
    val h = w * 0.5f
    drawRoundRect(color, Offset(x, y + h * 0.45f), Size(w, h * 0.55f), CornerRadius(h * 0.28f))
    drawCircle(color, h * 0.42f, Offset(x + w * 0.32f, y + h * 0.5f))
    drawCircle(color, h * 0.55f, Offset(x + w * 0.60f, y + h * 0.42f))
}

private fun DrawScope.sun(c: Offset, r: Float, color: Color) {
    drawCircle(color, r, c)
    val sw = r * 0.18f
    for (i in 0 until 8) {
        val a = i * Math.PI / 4
        val s = Offset(c.x + (r * 1.45f * cos(a)).toFloat(), c.y + (r * 1.45f * sin(a)).toFloat())
        val e = Offset(c.x + (r * 1.85f * cos(a)).toFloat(), c.y + (r * 1.85f * sin(a)).toFloat())
        drawLine(color, s, e, sw, StrokeCap.Round)
    }
}

@Composable
fun WeatherIcon(kind: Kind, size: Dp, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    val sunC = if (pal.isLight) Color(0xFFF2A516) else Color(0xFFFFC857)
    val cloudC = if (pal.isLight) Color(0xFF8A9696) else Color(0xFFCDD4D3)
    val dropC = if (pal.isLight) Color(0xFF3C7A99) else Color(0xFF6FA8C4)
    Canvas(modifier.size(size)) {
        val s = this.size.minDimension
        when (kind) {
            Kind.CLEAR -> sun(Offset(s / 2, s / 2), s * 0.22f, sunC)
            Kind.PARTLY -> { sun(Offset(s * 0.36f, s * 0.36f), s * 0.17f, sunC); cloud(s * 0.2f, s * 0.38f, s * 0.7f, cloudC) }
            Kind.CLOUDY -> cloud(s * 0.1f, s * 0.25f, s * 0.8f, cloudC)
            Kind.FOG -> { cloud(s * 0.12f, s * 0.12f, s * 0.76f, cloudC)
                for (i in 0..2) drawLine(cloudC, Offset(s * 0.2f, s * (0.62f + i * 0.12f)), Offset(s * 0.8f, s * (0.62f + i * 0.12f)), s * 0.05f, StrokeCap.Round) }
            Kind.RAIN -> { cloud(s * 0.1f, s * 0.12f, s * 0.8f, cloudC)
                for (i in 0..2) { val x = s * (0.32f + i * 0.17f); drawLine(dropC, Offset(x, s * 0.66f), Offset(x - s * 0.05f, s * 0.84f), s * 0.05f, StrokeCap.Round) } }
            Kind.SNOW -> { cloud(s * 0.1f, s * 0.12f, s * 0.8f, cloudC)
                for (i in 0..2) drawCircle(dropC, s * 0.035f, Offset(s * (0.32f + i * 0.17f), s * (0.72f + (i % 2) * 0.08f))) }
            Kind.STORM -> { cloud(s * 0.1f, s * 0.12f, s * 0.8f, cloudC)
                drawLine(sunC, Offset(s * 0.52f, s * 0.6f), Offset(s * 0.42f, s * 0.76f), s * 0.06f, StrokeCap.Round)
                drawLine(sunC, Offset(s * 0.42f, s * 0.76f), Offset(s * 0.56f, s * 0.76f), s * 0.06f, StrokeCap.Round)
                drawLine(sunC, Offset(s * 0.56f, s * 0.76f), Offset(s * 0.46f, s * 0.92f), s * 0.06f, StrokeCap.Round) }
        }
    }
}

@Composable
fun MicGlyph(color: Color, size: Dp = 20.dp, slashed: Boolean = false) {
    Canvas(Modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.09f
        drawRoundRect(color, Offset(s * 0.36f, s * 0.08f), Size(s * 0.28f, s * 0.48f), CornerRadius(s * 0.14f))
        drawArc(color, 0f, 180f, false, Offset(s * 0.22f, s * 0.22f), Size(s * 0.56f, s * 0.52f), style = Stroke(sw, cap = StrokeCap.Round))
        drawLine(color, Offset(s * 0.5f, s * 0.74f), Offset(s * 0.5f, s * 0.92f), sw, StrokeCap.Round)
        if (slashed) drawLine(color, Offset(s * 0.12f, s * 0.12f), Offset(s * 0.88f, s * 0.9f), sw, StrokeCap.Round)
    }
}

@Composable
fun GearGlyph(color: Color, size: Dp = 26.dp) {
    Canvas(Modifier.size(size)) {
        val s = this.size.minDimension
        val c = Offset(s / 2, s / 2)
        drawCircle(color, s * 0.2f, c, style = Stroke(s * 0.1f))
        for (i in 0 until 8) {
            val a = i * Math.PI / 4
            drawLine(color, Offset(c.x + (s * 0.32f * cos(a)).toFloat(), c.y + (s * 0.32f * sin(a)).toFloat()),
                Offset(c.x + (s * 0.44f * cos(a)).toFloat(), c.y + (s * 0.44f * sin(a)).toFloat()), s * 0.11f, StrokeCap.Round)
        }
    }
}

@Composable
fun NoteGlyph(color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val s = this.size.minDimension
        drawCircle(color, s * 0.13f, Offset(s * 0.38f, s * 0.72f))
        drawLine(color, Offset(s * 0.5f, s * 0.7f), Offset(s * 0.5f, s * 0.24f), s * 0.07f, StrokeCap.Round)
        drawLine(color, Offset(s * 0.5f, s * 0.24f), Offset(s * 0.74f, s * 0.34f), s * 0.07f, StrokeCap.Round)
    }
}

@Composable
fun BellGlyph(color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val s = this.size.minDimension
        drawArc(color, 180f, 180f, true, Offset(s * 0.22f, s * 0.16f), Size(s * 0.56f, s * 0.6f))
        drawRoundRect(color, Offset(s * 0.22f, s * 0.44f), Size(s * 0.56f, s * 0.3f), CornerRadius(s * 0.04f))
        drawRoundRect(color, Offset(s * 0.12f, s * 0.7f), Size(s * 0.76f, s * 0.07f), CornerRadius(s * 0.04f))
        drawCircle(color, s * 0.07f, Offset(s * 0.5f, s * 0.86f))
    }
}

/** Icon of a panel item (`icon` field): the weather glyphs plus wind and moon. */
@Composable
fun ItemIcon(icon: dev.frizz.tablet.net.PanelIcon, size: Dp, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    when (icon) {
        dev.frizz.tablet.net.PanelIcon.SUN -> WeatherIcon(Kind.CLEAR, size, modifier)
        dev.frizz.tablet.net.PanelIcon.CLOUD -> WeatherIcon(Kind.CLOUDY, size, modifier)
        dev.frizz.tablet.net.PanelIcon.RAIN -> WeatherIcon(Kind.RAIN, size, modifier)
        dev.frizz.tablet.net.PanelIcon.SNOW -> WeatherIcon(Kind.SNOW, size, modifier)
        dev.frizz.tablet.net.PanelIcon.STORM -> WeatherIcon(Kind.STORM, size, modifier)
        dev.frizz.tablet.net.PanelIcon.FOG -> WeatherIcon(Kind.FOG, size, modifier)
        dev.frizz.tablet.net.PanelIcon.WIND -> {
            val c = if (pal.isLight) Color(0xFF6B7978) else Color(0xFFCDD4D3)
            Canvas(modifier.size(size)) {
                val s = this.size.minDimension; val sw = s * 0.06f
                fun line(y: Float, x0: Float, x1: Float, curl: Float) {
                    val p = androidx.compose.ui.graphics.Path().apply {
                        moveTo(s * x0, s * y); lineTo(s * x1, s * y)
                        arcTo(androidx.compose.ui.geometry.Rect(Offset(s * x1 - s * curl, s * y - s * curl * 2), Size(s * curl * 2, s * curl * 2)), 90f, -240f, false)
                    }
                    drawPath(p, c, style = Stroke(sw, cap = StrokeCap.Round))
                }
                line(0.38f, 0.14f, 0.62f, 0.10f); line(0.58f, 0.14f, 0.74f, 0.09f)
                drawLine(c, Offset(s * 0.14f, s * 0.76f), Offset(s * 0.5f, s * 0.76f), sw, StrokeCap.Round)
            }
        }
        dev.frizz.tablet.net.PanelIcon.MOON -> {
            val c = if (pal.isLight) Color(0xFF8A7A3A) else Color(0xFFE8D9A0)
            Canvas(modifier.size(size)) {
                val s = this.size.minDimension
                val moon = androidx.compose.ui.graphics.Path.combine(
                    androidx.compose.ui.graphics.PathOperation.Difference,
                    androidx.compose.ui.graphics.Path().apply { addOval(androidx.compose.ui.geometry.Rect(Offset(s * 0.2f, s * 0.2f), Size(s * 0.6f, s * 0.6f))) },
                    androidx.compose.ui.graphics.Path().apply { addOval(androidx.compose.ui.geometry.Rect(Offset(s * 0.38f, s * 0.12f), Size(s * 0.56f, s * 0.56f))) },
                )
                drawPath(moon, c)
            }
        }
    }
}
