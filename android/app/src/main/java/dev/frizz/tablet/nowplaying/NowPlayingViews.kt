package dev.frizz.tablet.nowplaying

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import dev.frizz.tablet.net.UiCard
import dev.frizz.tablet.ui.LocalPalette
import dev.frizz.tablet.ui.NoteGlyph
import dev.frizz.tablet.ui.screens.ChromeButton
import kotlinx.coroutines.delay
import android.os.SystemClock
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip

/** The live session behind a now_playing card, or null for the hub's placeholder (or a card of an older track). */
@Composable
private fun liveFor(card: UiCard): NowPlayingData? {
    if (!NowPlayingCards.isLive(card)) return null
    val d by NowPlayingBus.data.collectAsState()
    return d?.takeIf { "np:" + it.track.key == card.items.firstOrNull() }
}

/** Album picture of a card: the registry bitmap that travelled with the card, else the hub's URL, else a note glyph. */
@Composable
fun NowPlayingArt(card: UiCard, modifier: Modifier, size: Dp) {
    val pal = LocalPalette.current
    val bmp = ArtRegistry.bitmap(card.image)
    when {
        bmp != null -> Image(bmp.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
        !card.image.isNullOrBlank() && !ArtRegistry.isLocal(card.image) -> AsyncImage(card.image, null, modifier, contentScale = ContentScale.Crop)
        else -> Box(modifier.background(pal.control), contentAlignment = Alignment.Center) { NoteGlyph(pal.textDim, size * 0.5f) }
    }
}

/** "Now playing" / "Paused" heading of the card. */
@Composable
fun NowPlayingLabel(card: UiCard) {
    val pal = LocalPalette.current
    val live = liveFor(card)
    val paused = live?.status == Status.PAUSED
    Text(if (paused) "Paused" else "Now playing", fontSize = 16.sp, color = if (paused) pal.textDim else pal.accent, fontWeight = FontWeight.Medium)
}

/** Progress, the Lyrics button and (once) the notification-access prompt, below the title of the card. */
@Composable
fun NowPlayingExtras(card: UiCard) {
    val pal = LocalPalette.current
    val ctx = LocalContext.current
    val live = liveFor(card)
    val access by NowPlayingBus.access.collectAsState()
    if (live != null) {
        if (live.clock.durationMs > 0 && live.clock.syncable) {
            Spacer(Modifier.height(12.dp))
            ProgressBar(live)
        }
        if (live.track.music && access) {
            Spacer(Modifier.height(12.dp))
            ChromeButton("Lyrics", onClick = { NowPlayingBus.actions?.openLyrics() })
        }
    } else if (!access && !card.items.firstOrNull().orEmpty().startsWith("np:")) {
        var done by remember { mutableStateOf(NotificationAccess.promptDone(ctx)) }
        if (!done) {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    "Turn on notification access to follow the song live", fontSize = 15.sp, color = pal.accent, fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f, fill = false).clip(RoundedCornerShape(8.dp)).clickable { NotificationAccess.markPromptDone(ctx); done = true; NotificationAccess.open(ctx) }.padding(vertical = 6.dp),
                )
                Text("Not now", fontSize = 15.sp, color = pal.textDim,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { NotificationAccess.markPromptDone(ctx); done = true }.padding(vertical = 6.dp, horizontal = 4.dp))
            }
        }
    }
}

/** Thin progress line. The position lives in a state read only while DRAWING, so the card never recomposes for it. */
@Composable
fun ProgressBar(d: NowPlayingData, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    val nowMs = remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(d.clock) {
        nowMs.longValue = SystemClock.elapsedRealtime()
        while (d.clock.playing) { delay(500); nowMs.longValue = SystemClock.elapsedRealtime() }
    }
    Canvas(modifier.fillMaxWidth().height(5.dp)) {
        val frac = d.clock.positionAt(nowMs.longValue)?.let { it.toFloat() / d.clock.durationMs.coerceAtLeast(1) }?.coerceIn(0f, 1f) ?: 0f
        val r = CornerRadius(size.height / 2)
        drawRoundRect(pal.control, Offset.Zero, size, r)
        if (frac > 0f) drawRoundRect(pal.accent, Offset.Zero, Size(size.width * frac, size.height), r)
    }
}
