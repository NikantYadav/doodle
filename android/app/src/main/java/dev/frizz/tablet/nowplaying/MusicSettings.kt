package dev.frizz.tablet.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.tools.SongTool
import dev.frizz.tablet.ui.LocalPalette
import dev.frizz.tablet.ui.Segmented
import dev.frizz.tablet.ui.ToggleRow
import java.util.Locale

/**
 * Settings > Music: the one-time notification-access step, and the lyrics options. [tick] changes when the screen comes back
 * from the system page, so the status row re-reads the permission.
 */
@Composable
fun MusicSettingsSection(store: SettingsStore, live: Settings, tick: Int) {
    val ctx = LocalContext.current
    val pal = LocalPalette.current
    @Suppress("UNUSED_EXPRESSION") tick
    val granted = NotificationAccess.isEnabled(ctx)
    var offset by remember(live.lyricsOffsetMs) { mutableFloatStateOf(live.lyricsOffsetMs.toFloat()) }

    Text(
        "To show what is playing right now (and to keep up when Spotify moves on to the next song), Frizz needs Android's " +
            "\"notification access\". It is only used to look at the media players: Frizz does not read, keep or send your notifications.",
        fontSize = 15.sp, color = pal.textDim,
    )
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(if (granted) pal.ok else pal.warn))
        Spacer(Modifier.width(14.dp))
        Text(if (granted) "Notification access: on" else "Notification access: off", fontSize = 17.sp, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = { NotificationAccess.open(ctx) }, modifier = Modifier.height(48.dp)) { Text(if (granted) "Open" else "Turn on", fontSize = 16.sp) }
    }
    if (!granted) Text("On the page that opens, switch \"Frizz\" on, then come back here.", fontSize = 13.sp, color = pal.textDim)

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Show lyrics automatically when music plays", fontSize = 17.sp, modifier = Modifier.weight(1f).padding(end = 16.dp))
        Switch(live.lyricsAuto, { store.save(store.current.copy(lyricsAuto = it)) })
    }
    val secs = offset / 1000f
    Text(
        when {
            offset == 0f -> "Lyrics timing: in step with the music"
            offset > 0f -> String.format(Locale.US, "Lyrics timing: %.2f s later", secs)
            else -> String.format(Locale.US, "Lyrics timing: %.2f s earlier", -secs)
        },
        fontSize = 17.sp,
    )
    Slider(offset, { offset = it }, valueRange = -3000f..3000f, steps = 23,
        onValueChangeFinished = { store.save(store.current.copy(lyricsOffsetMs = offset.toInt())) })
    Text("Bluetooth speakers play a little late: move the slider right until the highlighted line matches what you hear.", fontSize = 13.sp, color = pal.textDim)
    Text("Lyrics come from lrclib.net. Only the song title, artist, album and length are sent, nothing else.", fontSize = 13.sp, color = pal.textFaint)

    ToggleRow("Name songs playing nearby (\"what song is this?\")", live.songId) { store.save(store.current.copy(songId = it)) }
    if (live.songId) {
        Text("How long to listen", fontSize = 17.sp)
        Segmented(SongTool.SECONDS.map { "$it s" to "$it" }, "${live.songSeconds}") { store.save(store.current.copy(songSeconds = it.toInt())) }
        Text("Longer helps in a noisy room. The recording goes to your hub, which sends only an audio fingerprint to Shazam.",
            fontSize = 13.sp, color = pal.textFaint)
    }
}
