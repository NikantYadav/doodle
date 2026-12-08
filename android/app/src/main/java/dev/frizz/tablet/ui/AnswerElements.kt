package dev.frizz.tablet.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.frizz.tablet.net.SectionWidth
import dev.frizz.tablet.service.Answer
import dev.frizz.tablet.service.UiHandler
import dev.frizz.tablet.ui.screens.PanelLayout
import dev.frizz.tablet.ui.screens.SectionCard
import dev.frizz.tablet.ui.screens.panelAccent
import kotlinx.coroutines.delay

/** Colour of small marks and text of the elements: the mood's accent, else the panel's own. */
@Composable
fun answerAccent(a: Answer): Color {
    val pal = LocalPalette.current
    return MoodColors.accent(a.mood, pal.isLight) ?: panelAccent(a.panel!!.accent, pal)
}

/**
 * The answer elements: a fixed header (title, expand, close: they can never be pushed away) over its own scroll area.
 * Sections come in one after another when the answer is new; an update in place or a layout change does not replay that.
 * Used on the talking screen, on the home screen (same instance, so the scroll position survives) and in the sheet.
 */
@Composable
fun AnswerPane(answer: Answer, handler: UiHandler?, modifier: Modifier = Modifier, onClose: () -> Unit = { handler?.closeAnswer() }) {
    val panel = answer.panel ?: return
    val pal = LocalPalette.current
    val accent = answerAccent(answer)
    val fresh = remember(panel.id) { System.currentTimeMillis() - answer.shownAt < 2500 }
    val flash = remember(panel.id) { Animatable(0f) }
    LaunchedEffect(answer.updatedAt) { if (answer.updatedAt > 0) { flash.snapTo(1f); flash.animateTo(0f, tween(1500)) } }
    Column(
        modifier.pointerInput(Unit) {
            awaitPointerEventScope { while (true) { awaitPointerEvent(PointerEventPass.Initial); handler?.touchAnswer() } }
        },
    ) {
        Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), verticalAlignment = Alignment.Top) {
            Box(Modifier.padding(top = 6.dp).width(6.dp).height(48.dp).clip(RoundedCornerShape(3.dp)).background(accent))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Crossfade(panel.title, label = "atitle") { Text(it, fontSize = 38.sp, fontWeight = FontWeight.Bold, color = pal.text, lineHeight = 44.sp, maxLines = 2) }
                if (panel.subtitle.isNotBlank()) Crossfade(panel.subtitle, label = "asub") { Text(it, fontSize = 22.sp, color = pal.textDim, maxLines = 2) }
            }
            Spacer(Modifier.width(12.dp))
            RoundAction(onClick = { handler?.expandAnswer() }) { ExpandGlyph(pal.text) }
            Spacer(Modifier.width(10.dp))
            RoundAction(onClick = onClose) { dev.frizz.tablet.ui.screens.CloseGlyph(pal.text) }
        }
        BoxWithConstraints(
            // long content fades out at the bottom edge instead of being cut off
            Modifier.weight(1f).fillMaxWidth().graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    drawRect(Brush.verticalGradient(0.93f to Color.Black, 1f to Color.Transparent), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                },
        ) {
            val canPair = maxWidth >= PanelLayout.PAIR_MIN_DP.dp
            val rows = remember(panel.sections, canPair) { PanelLayout.rows(panel.sections, canPair) }
            // No IntrinsicSize anywhere in here: stats and tiles contain BoxWithConstraints, which crashes on intrinsic measurement.
            val scroll = key(panel.id) { rememberScrollState() }      // a new answer starts at the top
            Column(Modifier.fillMaxSize().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                rows.forEachIndexed { idx, row ->
                    key(panel.id, row.first().srcIndex, row.first().kind) {
                        Entrance(idx, play = fresh) {
                            if (row.size == 2) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                row.forEach { s -> Box(Modifier.weight(1f)) { SectionCard(panel.id, s, accent, flash.value, handler) } }
                            } else SectionCard(panel.id, row[0], accent, flash.value, handler)
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

/** One section arriving: fades in and rises a little, [index] x 110 ms after the answer showed up. Only graphicsLayer reads the value. */
@Composable
private fun Entrance(index: Int, play: Boolean, content: @Composable () -> Unit) {
    val a = remember { Animatable(if (play) 0f else 1f) }
    LaunchedEffect(Unit) { if (a.value < 1f) { delay(index * 110L); a.animateTo(1f, tween(480)) } }
    Box(Modifier.graphicsLayer { alpha = a.value; translationY = (1f - a.value) * 28.dp.toPx() }) { content() }
}

@Composable
private fun RoundAction(onClick: () -> Unit, content: @Composable () -> Unit) {
    val pal = LocalPalette.current
    Box(Modifier.size(56.dp).clip(CircleShape).background(pal.control).clickable(onClick = onClick), contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun ExpandGlyph(color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val s = size.minDimension; val sw = s * 0.11f
        drawLine(color, Offset(s * 0.58f, s * 0.12f), Offset(s * 0.88f, s * 0.12f), sw, StrokeCap.Round)
        drawLine(color, Offset(s * 0.88f, s * 0.12f), Offset(s * 0.88f, s * 0.42f), sw, StrokeCap.Round)
        drawLine(color, Offset(s * 0.88f, s * 0.12f), Offset(s * 0.56f, s * 0.44f), sw, StrokeCap.Round)
        drawLine(color, Offset(s * 0.42f, s * 0.88f), Offset(s * 0.12f, s * 0.88f), sw, StrokeCap.Round)
        drawLine(color, Offset(s * 0.12f, s * 0.88f), Offset(s * 0.12f, s * 0.58f), sw, StrokeCap.Round)
        drawLine(color, Offset(s * 0.12f, s * 0.88f), Offset(s * 0.44f, s * 0.56f), sw, StrokeCap.Round)
    }
}

/** The answer over an open video / article / web page / panel view: a sheet from the bottom. Its close button closes only the sheet. */
@Composable
fun AnswerSheet(answer: Answer, handler: UiHandler?, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    val accent = answerAccent(answer)
    val shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
    Box(
        modifier.fillMaxWidth().fillMaxHeight(0.62f).androidShadow(shape).clip(shape).background(pal.bg)
            .background(Brush.verticalGradient(listOf(accent.copy(alpha = if (pal.isLight) 0.12f else 0.16f), Color.Transparent), endY = 600f))
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },        // taps never fall through to a video behind
    ) {
        AnswerPane(answer, handler, Modifier.fillMaxSize().padding(start = 40.dp, end = 40.dp, top = 22.dp, bottom = 8.dp), onClose = { handler?.closeSheet() })
    }
}

private fun Modifier.androidShadow(shape: RoundedCornerShape): Modifier = this.then(Modifier.graphicsLayer { shadowElevation = 24.dp.toPx(); this.shape = shape; clip = false })
