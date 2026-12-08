package dev.frizz.tablet.ui

import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.frizz.tablet.data.NudgeLogic
import dev.frizz.tablet.data.NudgePrefs
import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.service.AssistantState

/** Settings > LifeOS. Like the theme, every change is saved and applied at once. */
@Composable
fun LifeSettingsSection(store: SettingsStore, live: Settings) {
    val pal = LocalPalette.current
    val n = live.nudges
    fun save(change: (NudgePrefs) -> NudgePrefs) = store.save(store.current.copy(nudges = change(store.current.nudges)))
    val state by AssistantState.state.collectAsState()

    val status = when {
        live.guestMode -> "Guest mode is on: nothing from LifeOS is said or shown."
        !n.on && !n.today -> "Both are off: Frizz does not ask LifeOS for anything on its own."
        state.life?.status == "ok" -> "Connected to LifeOS."
        state.life?.status == "off" -> "LifeOS is not set up on the hub (LIFEOS_URL, LIFEOS_EMAIL, LIFEOS_PASSWORD)."
        state.life?.status == "error" -> "The hub cannot read LifeOS right now."
        else -> "Waiting for the hub. An older hub does not answer this."
    }
    Text(status, fontSize = 14.sp, color = pal.textDim)

    ToggleRow("Show today on the home screen", n.today) { v -> save { it.copy(today = v) } }
    ToggleRow("Speak up about my day without being asked", n.on) { v -> save { it.copy(on = v) } }
    if (!n.on) return

    Heading("Timetable blocks")
    Segmented(listOf("Every block" to "all", "Key blocks" to "key", "Off" to "off"), n.blocks) { v -> save { it.copy(blocks = v) } }
    ToggleRow("Heads-up 15 minutes before blocks that need travel", n.headsUp) { v -> save { it.copy(headsUp = v) } }

    ToggleRow("Morning brief", n.morningOn) { v -> save { it.copy(morningOn = v) } }
    if (n.morningOn) Row(verticalAlignment = Alignment.CenterVertically) {
        Text("At", fontSize = 16.sp, color = pal.textDim)
        Spacer(Modifier.width(14.dp))
        TimeButton(n.morning, live.use24h) { v -> save { it.copy(morning = v) } }
    }

    Heading("What is still left")
    n.checkins.forEachIndexed { i, time ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            TimeButton(time, live.use24h) { v -> save { it.copy(checkins = NudgeLogic.times(it.checkins.filterIndexed { j, _ -> j != i } + v)) } }
            Spacer(Modifier.width(12.dp))
            TextButton(onClick = { save { it.copy(checkins = it.checkins.filterIndexed { j, _ -> j != i }) } }) { Text("Remove", fontSize = 15.sp) }
        }
    }
    if (n.checkins.size < NudgeLogic.MAX_CHECKINS) TimeButton("18:00", live.use24h, label = "Add a time") { v ->
        save { it.copy(checkins = NudgeLogic.times(it.checkins + v)) }
    }

    ToggleRow("Quiet hours for timetable blocks", n.quietOn) { v -> save { it.copy(quietOn = v) } }
    if (n.quietOn) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("From", fontSize = 16.sp, color = pal.textDim)
        TimeButton(n.quietFrom, live.use24h) { v -> save { it.copy(quietFrom = v) } }
        Text("to", fontSize = 16.sp, color = pal.textDim)
        TimeButton(n.quietTo, live.use24h) { v -> save { it.copy(quietTo = v) } }
    }

    Heading("How to tell me")
    Segmented(listOf("Voice" to "voice", "Chime only" to "chime", "Silent card" to "silent"), n.sound) { v -> save { it.copy(sound = v) } }
    if (n.sound == "voice") ToggleRow("Only chime while music or a video plays", n.chimeOverMedia) { v -> save { it.copy(chimeOverMedia = v) } }
    Text("Changes apply at once. Done and skipped things are not repeated.", fontSize = 13.sp, color = pal.textDim)
}

@Composable
private fun Heading(text: String) = Text(text, fontSize = 17.sp, fontWeight = FontWeight.Medium)

/** "08:35" or "8:35 AM", following the clock setting. */
fun clockText(time: String, use24h: Boolean): String {
    val (h, m) = time.split(':').map { it.toInt() }
    return if (use24h) time else "%d:%02d %s".format(java.util.Locale.US, (h + 11) % 12 + 1, m, if (h < 12) "AM" else "PM")
}

/** Shows [time] (or [label]); tapping opens the system time picker starting at [time]. */
@Composable
private fun TimeButton(time: String, use24h: Boolean, label: String? = null, onPick: (String) -> Unit) {
    val ctx = LocalContext.current
    val pal = LocalPalette.current
    val dark = !pal.isLight
    OutlinedButton(
        onClick = {
            val (h, m) = time.split(':').map { it.toInt() }
            val theme = if (dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert
            TimePickerDialog(ctx, theme, { _, hour, minute -> NudgeLogic.time("$hour:%02d".format(java.util.Locale.US, minute))?.let(onPick) }, h, m, use24h).show()
        },
        modifier = Modifier.height(52.dp),
    ) { Text(label ?: clockText(time, use24h), fontSize = 17.sp, color = pal.text) }
}
