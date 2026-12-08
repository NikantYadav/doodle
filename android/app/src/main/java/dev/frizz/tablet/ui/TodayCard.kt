package dev.frizz.tablet.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.data.TodayLogic
import dev.frizz.tablet.service.UiBus
import dev.frizz.tablet.service.UiState
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Home screen: the block that runs now, the next one and what is still open. Tapping asks Frizz about it. */
@Composable
fun TodayCard(state: UiState, settings: Settings, minute: ZonedDateTime, modifier: Modifier = Modifier) {
    if (!settings.nudges.today || state.guest || settings.guestMode) return
    // `minute` is the start of the shown minute, so a block that starts on it is already "now".
    val glance = TodayLogic.glance(state.life, state.lifeAt, minute.toInstant().toEpochMilli(), minute.toLocalDate().toString()) ?: return
    val pal = LocalPalette.current
    Glass(modifier, corner = 28.dp) {
        Column(
            Modifier.fillMaxWidth().clickable { UiBus.handler?.say("What's left today?") }.padding(horizontal = 28.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            glance.now?.let { Line("Now", it, big = true) }
            glance.next?.let { b ->
                val at = Instant.ofEpochMilli(b.atMs).atZone(minute.zone)
                    .format(DateTimeFormatter.ofPattern(if (settings.use24h) "HH:mm" else "h:mm a", Locale.US))
                Line("Next", "${b.title}  ·  $at", big = glance.now == null)
            }
            TodayLogic.leftLine(glance)?.let { Line("Left", it, color = pal.textDim) }
        }
    }
}

@Composable
private fun Line(label: String, text: String, big: Boolean = false, color: androidx.compose.ui.graphics.Color = LocalPalette.current.text) {
    val pal = LocalPalette.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label.uppercase(), fontSize = 13.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold, color = pal.accent, modifier = Modifier.width(72.dp))
        Text(text, fontSize = if (big) 28.sp else 20.sp, fontWeight = if (big) FontWeight.SemiBold else FontWeight.Normal, color = color,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
