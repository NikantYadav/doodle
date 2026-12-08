package dev.frizz.tablet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.frizz.tablet.net.Panel
import dev.frizz.tablet.service.UiBus
import dev.frizz.tablet.service.UiState
import dev.frizz.tablet.ui.screens.accentColor
import dev.frizz.tablet.ui.screens.panelFraction
import dev.frizz.tablet.ui.screens.panelSummary

/** Pinned panels (compact cards that open full size) for the home screen. Renders nothing when there are none. */
@Composable
fun PinnedRow(state: UiState, modifier: Modifier = Modifier, cardWidth: Dp = 280.dp) {
    if (state.pinnedPanels.isEmpty()) return
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        state.pinnedPanels.take(6).forEach { PinnedPanelCard(it, cardWidth) }
    }
}

@Composable
fun PinnedPanelCard(p: Panel, width: Dp) {
    val pal = LocalPalette.current
    val accent = accentColor(p.accent, pal.isLight)
    val frac = panelFraction(p)
    Glass(Modifier.width(width).height(124.dp), corner = 24.dp) {
        Row(Modifier.fillMaxWidth().clickable { UiBus.handler?.openPanel(p) }) {
            Box(Modifier.width(6.dp).fillMaxHeight().background(accent))
            Column(Modifier.padding(start = 18.dp, end = 16.dp, top = 14.dp, bottom = 14.dp).weight(1f), verticalArrangement = Arrangement.SpaceBetween) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(p.title, fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = pal.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(panelSummary(p), fontSize = 16.sp, color = pal.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 21.sp)
                }
                if (frac != null) Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(accent.copy(alpha = 0.2f))) {
                    Box(Modifier.fillMaxWidth(frac).height(6.dp).clip(RoundedCornerShape(3.dp)).background(accent))
                }
            }
        }
    }
}
