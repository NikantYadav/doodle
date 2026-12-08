package dev.frizz.tablet.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.frizz.tablet.net.Accent
import dev.frizz.tablet.service.Phase
import dev.frizz.tablet.service.UiState
import dev.frizz.tablet.ui.LocalPalette
import dev.frizz.tablet.ui.tailText

/** Accent colours of panels (names are the contract's; VIOLET maps to a neutral grey, never purple), tuned separately for the dark and the light theme. */
/** Blue is what a panel gets when nobody chose a colour, so there the app's theme colour is used. */
fun panelAccent(a: Accent, pal: dev.frizz.tablet.ui.FrizzPalette): Color = if (a == Accent.BLUE) pal.accent else accentColor(a, pal.isLight)

fun accentColor(a: Accent, light: Boolean): Color = if (light) when (a) {
    Accent.BLUE -> Color(0xFF456580); Accent.TEAL -> Color(0xFF0C7A6C); Accent.VIOLET -> Color(0xFF55605F)
    Accent.AMBER -> Color(0xFF9A6200); Accent.ROSE -> Color(0xFFB3423A); Accent.GREEN -> Color(0xFF167A50)
} else when (a) {
    Accent.BLUE -> Color(0xFF8FA8C0); Accent.TEAL -> Color(0xFF45C2AE); Accent.VIOLET -> Color(0xFFB0B8B7)
    Accent.AMBER -> Color(0xFFE0A540); Accent.ROSE -> Color(0xFFE07468); Accent.GREEN -> Color(0xFF4CBF86)
}

@Composable
fun CloseGlyph(color: Color, size: Dp = 22.dp) {
    Canvas(Modifier.size(size)) {
        val s = this.size.minDimension; val sw = s * 0.11f
        drawLine(color, Offset(s * 0.2f, s * 0.2f), Offset(s * 0.8f, s * 0.8f), sw, StrokeCap.Round)
        drawLine(color, Offset(s * 0.8f, s * 0.2f), Offset(s * 0.2f, s * 0.8f), sw, StrokeCap.Round)
    }
}

@Composable
fun ChromeButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, emphasised: Boolean = false) {
    val pal = LocalPalette.current
    Box(
        modifier.height(48.dp).clip(RoundedCornerShape(24.dp))
            .background(if (emphasised) pal.accent else pal.control)
            .clickable(onClick = onClick).padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = if (emphasised) (if (pal.isLight) Color.White else Color(0xFF08100F)) else pal.text, maxLines = 1) }
}

/** Small "Listening / Speaking" pill with the tail of the transcript, so a conversation stays visible on top of any screen. */
@Composable
fun ConversationChip(ui: UiState, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    val on = ui.phase != Phase.IDLE
    AnimatedVisibility(on, modifier = modifier, enter = fadeIn(tween(250)), exit = fadeOut(tween(250))) {
        val label = when (ui.phase) {
            Phase.LISTENING -> "Listening"; Phase.THINKING -> "Thinking"; Phase.SPEAKING -> "Speaking"
            Phase.CONNECTING -> "Connecting"; Phase.ERROR -> ui.error ?: "Error"; Phase.IDLE -> ""
        }
        val dot = when (ui.phase) { Phase.ERROR -> pal.danger; Phase.SPEAKING -> pal.orbCore.getValue(Phase.SPEAKING); Phase.THINKING -> pal.orbCore.getValue(Phase.THINKING); else -> pal.orbCore.getValue(Phase.LISTENING) }
        val line = (if (ui.outputText.isNotBlank()) ui.outputText else ui.inputText).let { tailText(it, 90) }
        Row(
            Modifier.clip(RoundedCornerShape(26.dp)).background(pal.glass).padding(horizontal = 18.dp, vertical = 10.dp).animateContentSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(10.dp))
            Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = pal.text, maxLines = 1)
            if (line.isNotBlank() && ui.phase != Phase.ERROR) {
                Spacer(Modifier.width(12.dp))
                Text(line, fontSize = 16.sp, color = pal.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(360.dp))
            }
        }
    }
}

/**
 * Top bar shared by every full-screen thing. The close button and the conversation pill live HERE, outside the content,
 * so nothing is ever drawn over a video player or a generated app (and an app can't cover or imitate the close button).
 */
@Composable
fun ScreenChrome(
    title: String,
    ui: UiState,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    leading: String = "",
    showBar: Boolean = true,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    val pal = LocalPalette.current
    Column(modifier.fillMaxSize().background(pal.bg)) {
        if (showBar) Row(Modifier.fillMaxWidth().height(68.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(52.dp).clip(CircleShape).background(pal.control).clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) { CloseGlyph(pal.text) }
            Spacer(Modifier.width(16.dp))
            if (leading.isNotBlank()) { Text(leading, fontSize = 26.sp); Spacer(Modifier.width(10.dp)) }
            Text(title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = pal.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                actions()
                ConversationChip(ui)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { content() }
    }
}
