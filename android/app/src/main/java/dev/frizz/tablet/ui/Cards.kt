package dev.frizz.tablet.ui

import android.graphics.drawable.BitmapDrawable
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import dev.frizz.tablet.net.UiCard
import dev.frizz.tablet.service.TimerInfo
import kotlinx.coroutines.delay
import java.util.Locale

/** Quiet solid surface. No border, no translucency; in the light theme a barely visible soft shadow separates it from the page. */
@Composable
fun Glass(modifier: Modifier = Modifier, corner: Dp = 28.dp, content: @Composable BoxScope.() -> Unit) {
    val pal = LocalPalette.current
    val shape = RoundedCornerShape(corner)
    Box(
        modifier
            .then(if (pal.isLight) Modifier.shadow(3.dp, shape, ambientColor = pal.shadow.copy(alpha = 0.10f), spotColor = pal.shadow.copy(alpha = 0.10f)) else Modifier)
            .clip(shape).background(pal.glass),
        content = content,
    )
}

/** Dominant colour of the album art, used to tint the aurora while music plays. */
@Composable
fun rememberAlbumTint(url: String?): State<Color?> {
    val ctx = LocalContext.current
    return produceState<Color?>(null, url) {
        value = null
        if (dev.frizz.tablet.nowplaying.ArtRegistry.isLocal(url)) {      // live art: the tint was computed from this very picture
            value = dev.frizz.tablet.nowplaying.ArtRegistry.tint(url)?.let { Color(it) }
            return@produceState
        }
        if (url.isNullOrBlank()) return@produceState
        try {
            val req = ImageRequest.Builder(ctx).data(url).size(48).allowHardware(false).build()
            val bmp = ((ctx.imageLoader.execute(req) as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap
            if (bmp != null) {
                val px = IntArray(bmp.width * bmp.height)
                bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                value = DominantColor.fromPixels(px)?.let { DominantColor.subdue(it) }?.let { Color(0xFF000000.toInt() or it) }
            }
        } catch (_: Exception) {}
    }
}

private val cardSpec = fadeIn(tween(450)) + slideInVertically(tween(450)) { it / 8 }

/** Animated slot for the current card (enter/exit + size animation). */
@Composable
fun CardSlot(card: UiCard?, modifier: Modifier = Modifier, large: Boolean = false) {
    AnimatedContent(
        targetState = card, modifier = modifier.animateContentSize(tween(350)),
        transitionSpec = { cardSpec togetherWith fadeOut(tween(250)) }, label = "card",
    ) { c -> if (c != null) UiCardView(c, large = large) else Spacer(Modifier.height(0.dp)) }
}

/** "2. Some title - Site" -> "open number 2"; null for rows that are not numbered results. */
fun listRowSay(item: String): String? =
    Regex("^\\s*(\\d{1,2})\\.\\s+\\S").find(item)?.groupValues?.get(1)?.let { "open number $it" }

@Composable
fun UiCardView(card: UiCard, modifier: Modifier = Modifier, large: Boolean = false) {
    val pal = LocalPalette.current
    when (card.type) {
        "now_playing" -> NowPlayingCard(card, modifier, art = if (large) 168.dp else 104.dp)
        "song" -> SongCard(card, modifier, art = if (large) 168.dp else 104.dp)
        "list" -> Glass(modifier.fillMaxWidth()) {
            Column(Modifier.padding(28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!card.title.isNullOrBlank()) Text(card.title, fontSize = 28.sp, fontWeight = FontWeight.SemiBold, color = pal.text)
                if (!card.subtitle.isNullOrBlank()) Text(card.subtitle, fontSize = 18.sp, color = pal.textDim)
                Spacer(Modifier.height(4.dp))
                card.items.take(7).forEachIndexed { i, it ->
                    // Rows of a find_articles list ("2. Title - Publication") are tappable: "open number 2" goes to Frizz.
                    val say = listRowSay(it)
                    Row(
                        Modifier.fillMaxWidth().then(if (say != null) Modifier.clip(RoundedCornerShape(14.dp)).clickable { dev.frizz.tablet.service.UiBus.handler?.say(say) }.padding(vertical = 8.dp) else Modifier),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(pal.accent))
                        Spacer(Modifier.width(16.dp))
                        Text(it, fontSize = 22.sp, color = pal.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (say != null) { Spacer(Modifier.width(12.dp)); Text("›", fontSize = 30.sp, color = pal.textDim) }
                    }
                }
            }
        }
        else -> Glass(modifier.fillMaxWidth()) {
            Column(Modifier.padding(28.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!card.title.isNullOrBlank()) Text(card.title, fontSize = 28.sp, fontWeight = FontWeight.SemiBold, color = pal.text)
                if (!card.subtitle.isNullOrBlank()) Text(card.subtitle, fontSize = 22.sp, color = pal.textDim, lineHeight = 30.sp)
                card.items.take(6).forEach { Text(it, fontSize = 20.sp, color = pal.text) }
            }
        }
    }
}

/** A song named by identify_song: not playing here, so no progress or lyrics. */
@Composable
private fun SongCard(card: UiCard, modifier: Modifier, art: Dp) {
    val pal = LocalPalette.current
    Glass(modifier.fillMaxWidth()) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            dev.frizz.tablet.nowplaying.NowPlayingArt(card, Modifier.size(art).clip(RoundedCornerShape(art * 0.14f)), art)
            Spacer(Modifier.width(24.dp))
            Column(Modifier.weight(1f)) {
                Text("Heard nearby", fontSize = 16.sp, color = pal.accent, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text(card.title.orEmpty(), fontSize = if (art > 120.dp) 34.sp else 24.sp, fontWeight = FontWeight.SemiBold, color = pal.text,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = if (art > 120.dp) 40.sp else 30.sp)
                if (!card.subtitle.isNullOrBlank())
                    Text(card.subtitle, fontSize = if (art > 120.dp) 22.sp else 18.sp, color = pal.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
fun NowPlayingCard(card: UiCard, modifier: Modifier = Modifier, art: Dp) {
    val pal = LocalPalette.current
    Glass(modifier.fillMaxWidth()) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            val shape = RoundedCornerShape(art * 0.14f)
            val artMod = Modifier.size(art)
                                .clip(shape)
            dev.frizz.tablet.nowplaying.NowPlayingArt(card, artMod, art)
            Spacer(Modifier.width(24.dp))
            Column(Modifier.weight(1f)) {
                dev.frizz.tablet.nowplaying.NowPlayingLabel(card)
                Spacer(Modifier.height(6.dp))
                Text(card.title.orEmpty(), fontSize = if (art > 120.dp) 34.sp else 24.sp, fontWeight = FontWeight.SemiBold, color = pal.text,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = if (art > 120.dp) 40.sp else 30.sp)
                if (!card.subtitle.isNullOrBlank())
                    Text(card.subtitle, fontSize = if (art > 120.dp) 22.sp else 18.sp, color = pal.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp))
                dev.frizz.tablet.nowplaying.NowPlayingExtras(card)
            }
        }
    }
}

fun fmtLeft(sec: Long): String =
    if (sec >= 3600) String.format(Locale.US, "%d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60)
    else String.format(Locale.US, "%d:%02d", sec / 60, sec % 60)

@Composable
private fun rememberNowMs(periodMs: Long = 500): State<Long> {
    val st = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { st.longValue = System.currentTimeMillis(); delay(periodMs) } }
    return st
}

/** Big circular countdown ring with the remaining time in the middle. */
@Composable
fun TimerCard(t: TimerInfo, modifier: Modifier = Modifier, ring: Dp = 176.dp) {
    val pal = LocalPalette.current
    val now by rememberNowMs()
    val left = ((t.endAtMs - now) / 1000.0)
    val frac = (left / t.totalSec.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
    val c = pal.warn
    Glass(modifier.fillMaxWidth()) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(ring), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(ring)) {
                    val sw = size.minDimension * 0.065f
                    val inset = sw / 2
                    val tl = Offset(inset, inset); val sz = Size(size.width - sw, size.height - sw)
                    drawArc(c.copy(alpha = 0.16f), 0f, 360f, false, tl, sz, style = Stroke(sw))
                    drawArc(c, -90f, 360f * frac, false, tl, sz, style = Stroke(sw, cap = StrokeCap.Round))
                }
                Text(fmtLeft(left.toLong().coerceAtLeast(0) + if (left % 1.0 > 0) 1 else 0), fontSize = (ring.value * 0.24f).sp,
                    fontWeight = FontWeight.Light, color = pal.text)
            }
            Spacer(Modifier.width(24.dp))
            Column(Modifier.weight(1f)) {
                Text("Timer", fontSize = 16.sp, color = c, fontWeight = FontWeight.Medium)
                Text(t.label.ifBlank { "Countdown" }, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = pal.text,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

/** Compact chip with a mini ring, for additional timers / the conversation view. */
@Composable
fun TimerChip(t: TimerInfo, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    val now by rememberNowMs()
    val left = ((t.endAtMs - now) / 1000).coerceAtLeast(0)
    val frac = ((t.endAtMs - now).toFloat() / (t.totalSec.coerceAtLeast(1) * 1000f)).coerceIn(0f, 1f)
    val c = pal.warn
    Glass(modifier, corner = 50.dp) {
        Row(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(28.dp)) {
                val sw = 4.dp.toPx()
                drawArc(c.copy(alpha = 0.2f), 0f, 360f, false, Offset(sw / 2, sw / 2), Size(size.width - sw, size.height - sw), style = Stroke(sw))
                drawArc(c, -90f, 360f * frac, false, Offset(sw / 2, sw / 2), Size(size.width - sw, size.height - sw), style = Stroke(sw, cap = StrokeCap.Round))
            }
            Spacer(Modifier.width(14.dp))
            Text(fmtLeft(left), fontSize = 26.sp, fontWeight = FontWeight.Medium, color = pal.text)
            if (t.label.isNotBlank()) Text("  ${t.label}", fontSize = 18.sp, color = pal.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
