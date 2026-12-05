package dev.frizz.tablet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.frizz.tablet.service.Phase
import dev.frizz.tablet.service.UiState
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun phaseLabel(s: UiState): String = when (s.phase) {
    Phase.IDLE -> if (s.wakeWordActive) "Say “${s.wakeWordLabel}” or tap" else "Tap to talk"
    Phase.CONNECTING -> "Connecting…"
    Phase.LISTENING -> "Listening"
    Phase.THINKING -> "Thinking"
    Phase.SPEAKING -> "Speaking"
    Phase.ERROR -> s.error ?: "Error"
}

@Composable
fun AmbientScreen(
    state: UiState,
    night: Boolean,
    onTap: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismissAlarm: () -> Unit,
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(500) } }
    val zone = ZoneId.systemDefault()
    val t = Instant.ofEpochMilli(now).atZone(zone)
    val timeText = t.format(DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault()))
    val dateText = t.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.getDefault()))
    val dimAlpha = if (night && state.phase == Phase.IDLE) 0.45f else 1f

    Box(Modifier.fillMaxSize().background(FrizzColors.Bg)) {
        Row(Modifier.fillMaxSize().padding(horizontal = 56.dp, vertical = 32.dp), horizontalArrangement = Arrangement.spacedBy(48.dp)) {
            // Left: clock, date, timers
            Column(Modifier.weight(1f).fillMaxSize().alpha(dimAlpha), verticalArrangement = Arrangement.Center) {
                Text(timeText, fontSize = 180.sp, fontWeight = FontWeight.Thin, color = Color.White, lineHeight = 190.sp)
                Text(dateText, fontSize = 34.sp, color = FrizzColors.TextDim)
                Spacer(Modifier.height(28.dp))
                state.timers.forEach { tm ->
                    val left = ((tm.endAtMs - now) / 1000).coerceAtLeast(0)
                    Row(
                        Modifier.padding(bottom = 10.dp).clip(RoundedCornerShape(50)).background(FrizzColors.Surface)
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("⏱  ", fontSize = 26.sp)
                        Text(String.format(Locale.US, "%d:%02d:%02d", left / 3600, (left % 3600) / 60, left % 60),
                            fontSize = 32.sp, fontWeight = FontWeight.Medium, color = FrizzColors.Amber)
                        if (tm.label.isNotBlank()) Text("   ${tm.label}", fontSize = 22.sp, color = FrizzColors.TextDim)
                    }
                }
                if (state.status.isNotBlank()) {
                    Text(state.status, fontSize = 18.sp, color = FrizzColors.Amber, modifier = Modifier.padding(top = 12.dp))
                }
                if (state.hubReachable == false) {
                    Text("Hub unreachable", fontSize = 16.sp, color = FrizzColors.Red, modifier = Modifier.padding(top = 6.dp))
                }
            }

            // Right: orb, status, transcripts, card
            Column(Modifier.weight(1f).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Box(
                    Modifier.clip(RoundedCornerShape(200.dp)).clickable(
                        interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onTap,
                    ),
                ) { Orb(state.phase, state.micLevel, dim = night && state.phase == Phase.IDLE, size = 260.dp) }
                Text(phaseLabel(state), fontSize = 22.sp, color = if (state.phase == Phase.ERROR) FrizzColors.Red else FrizzColors.TextDim,
                    textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(14.dp))
                if (state.inputText.isNotBlank())
                    Text("“${state.inputText.trim()}”", fontSize = 26.sp, color = Color.White.copy(alpha = 0.75f),
                        textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
                if (state.outputText.isNotBlank())
                    Text(state.outputText.trim(), fontSize = 28.sp, color = Color.White, fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                state.card?.let { UiCardView(it, Modifier.fillMaxWidth().padding(top = 18.dp).alpha(dimAlpha)) }
            }
        }

        // Settings gear
        Text("⚙", fontSize = 34.sp, color = FrizzColors.TextDim.copy(alpha = 0.6f),
            modifier = Modifier.align(Alignment.TopEnd).padding(20.dp).clickable(onClick = onOpenSettings).padding(8.dp))

        if (state.alarmRinging) {
            Box(
                Modifier.fillMaxSize().background(Color(0xCC000000)).clickable(onClick = onDismissAlarm),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("⏰", fontSize = 96.sp)
                    Text(state.card?.subtitle ?: "Timer done", fontSize = 44.sp, color = FrizzColors.Amber, fontWeight = FontWeight.SemiBold)
                    Text("Tap to dismiss", fontSize = 22.sp, color = FrizzColors.TextDim, modifier = Modifier.padding(top = 12.dp))
                }
            }
        }
        if (night && state.phase == Phase.IDLE && !state.alarmRinging) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))
        }
    }
}
