package dev.frizz.tablet.ui.screens

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.frizz.tablet.lyrics.LrcLine
import dev.frizz.tablet.lyrics.LrcParser
import dev.frizz.tablet.lyrics.Lyrics
import dev.frizz.tablet.lyrics.LyricsState
import dev.frizz.tablet.nowplaying.NowPlayingArt
import dev.frizz.tablet.nowplaying.ArtRegistry
import dev.frizz.tablet.nowplaying.NowPlayingBus
import dev.frizz.tablet.nowplaying.NowPlayingCards
import dev.frizz.tablet.nowplaying.NowPlayingData
import dev.frizz.tablet.nowplaying.ProgressBar
import dev.frizz.tablet.nowplaying.Status
import dev.frizz.tablet.ui.AuroraBackground
import dev.frizz.tablet.ui.AuroraMood
import dev.frizz.tablet.ui.LocalPalette
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/** True when the line needs the system font (Manrope has no Devanagari, Gurmukhi, ...); the platform then picks Noto per script. */
fun needsSystemFont(text: String): Boolean = text.any { c ->
    val s = Character.UnicodeScript.of(c.code)
    s != Character.UnicodeScript.LATIN && s != Character.UnicodeScript.COMMON && s != Character.UnicodeScript.INHERITED
}

/** Lyrics layer of the home screen. Hidden (not closed) while a conversation, an alert or any full-screen thing is up. */
@Composable
fun LyricsOverlay(allowed: Boolean, offsetMs: Int) {
    val open by NowPlayingBus.lyricsOpen.collectAsState()
    val data by NowPlayingBus.data.collectAsState()
    var last by remember { mutableStateOf<NowPlayingData?>(null) }
    SideEffect { if (data != null) last = data }
    val shown = data ?: last
    AnimatedVisibility(allowed && open && data != null, enter = fadeIn(tween(350)), exit = fadeOut(tween(250))) {
        if (shown != null) LyricsScreen(shown, offsetMs, onClose = { NowPlayingBus.actions?.closeLyrics() })
    }
}

@Composable
fun LyricsScreen(data: NowPlayingData, offsetMs: Int, onClose: () -> Unit) {
    val pal = LocalPalette.current
    val state by NowPlayingBus.lyrics.collectAsState()
    BackHandler(onBack = onClose)
    val tint = data.track.art?.tint?.let { Color(it) }
    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }) {
        val landscape = maxWidth > maxHeight
        AuroraBackground(AuroraMood.IDLE, tint = tint, animate = false)
        val body: @Composable (Modifier) -> Unit = { m -> LyricsBody(data, state, offsetMs, landscape, m) }
        if (landscape) {
            Row(Modifier.fillMaxSize().padding(start = 64.dp, end = 32.dp, top = 24.dp, bottom = 24.dp), horizontalArrangement = Arrangement.spacedBy(48.dp)) {
                Column(Modifier.width(300.dp).fillMaxHeight(), verticalArrangement = Arrangement.Center) { Header(data, art = 260.dp, stacked = true) }
                body(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxSize().padding(start = 40.dp, end = 40.dp, top = 24.dp, bottom = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(end = 64.dp)) { Header(data, art = 112.dp, stacked = false) }
                Spacer(Modifier.height(12.dp))
                body(Modifier.weight(1f).fillMaxWidth())
            }
        }
        Box(
            Modifier.align(Alignment.TopEnd).padding(12.dp).size(56.dp).clip(CircleShape).background(pal.control).clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) { CloseGlyph(pal.text) }
    }
}

@Composable
private fun Header(d: NowPlayingData, art: Dp, stacked: Boolean) {
    val pal = LocalPalette.current
    val card = remember(d.track.key, d.track.art?.id) { NowPlayingCards.liveCard(d) }
    @Composable fun texts(mod: Modifier) {
        Column(mod) {
            Text(d.track.title, fontSize = if (stacked) 30.sp else 26.sp, fontWeight = FontWeight.SemiBold, color = pal.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
                lineHeight = if (stacked) 38.sp else 32.sp, fontFamily = if (needsSystemFont(d.track.title)) FontFamily.Default else null)
            if (d.track.artist.isNotBlank()) Text(d.track.artist, fontSize = if (stacked) 21.sp else 19.sp, color = pal.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp), fontFamily = if (needsSystemFont(d.track.artist)) FontFamily.Default else null)
            if (d.status == Status.PAUSED) Text("Paused", fontSize = 16.sp, color = pal.textDim, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 6.dp))
        }
    }
    val shape = RoundedCornerShape(art * 0.08f)
    if (stacked) {
        Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
            NowPlayingArt(card, Modifier.size(art).clip(shape), art)
            texts(Modifier.fillMaxWidth())
            if (d.clock.durationMs > 0 && d.clock.syncable) ProgressBar(d)
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NowPlayingArt(card, Modifier.size(art).clip(shape), art)
            Spacer(Modifier.width(20.dp))
            texts(Modifier.weight(1f))
        }
    }
}

@Composable
private fun LyricsBody(d: NowPlayingData, state: LyricsState, offsetMs: Int, landscape: Boolean, modifier: Modifier) {
    val pal = LocalPalette.current
    val key = d.track.key
    val ready = (state as? LyricsState.Ready)?.takeIf { it.key == key }
    when {
        ready != null && ready.lyrics.hasSynced && d.clock.syncable ->
            SyncedLyrics(ready.lyrics.synced!!, d, offsetMs, landscape, modifier)
        ready != null -> PlainLyrics(ready.lyrics, landscape, modifier)
        else -> {
            // Only a settled answer for THIS song gets text; while the answer is on its way (or still belongs to the previous song) the area stays empty.
            val msg = when {
                state is LyricsState.Instrumental && state.key == key -> "Instrumental"
                state is LyricsState.NotFound && state.key == key -> "No lyrics found"
                state is LyricsState.Failed && state.key == key -> "No lyrics found"
                state is LyricsState.None && !d.track.music -> "No lyrics found"
                else -> ""
            }
            Box(modifier, contentAlignment = Alignment.Center) {
                if (msg.isNotEmpty()) Text(msg, fontSize = 24.sp, color = pal.textFaint, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun lyricStyle(text: String, sp: TextUnit): TextStyle {
    val indic = needsSystemFont(text)
    return TextStyle(
        fontSize = sp, fontWeight = FontWeight.Medium, fontFamily = if (indic) FontFamily.Default else dev.frizz.tablet.ui.Manrope,
        lineHeight = sp * (if (indic) 1.5f else 1.32f),
    )
}

/** Time-synced lyrics: the current line strong, the rest dimmer by distance, smooth scroll, recomposition only when the line changes. */
@Composable
private fun SyncedLyrics(lines: List<LrcLine>, d: NowPlayingData, offsetMs: Int, landscape: Boolean, modifier: Modifier) {
    val pal = LocalPalette.current
    val listState = rememberLazyListState()
    val clk = d.clock
    // The only state that drives the list. It is written only when the line number changes.
    val index by produceState(-1, lines, clk, offsetMs) {
        while (true) {
            val pos = clk.positionAt(SystemClock.elapsedRealtime())
            if (pos == null) { value = -1; if (!clk.playing) awaitCancellation() else { delay(250); continue } }
            // positive offset = lyrics later (Bluetooth audio lags): look up an earlier moment of the song
            val p = pos!! - offsetMs
            val idx = LrcParser.indexAt(lines, p)
            if (value != idx) value = idx
            if (!clk.playing) awaitCancellation()
            val next = lines.getOrNull(idx + 1)?.timeMs
            val wait = if (next == null) 500L else ((next - p) / clk.speed.coerceAtLeast(0.1f)).toLong()
            delay(wait.coerceIn(30L, 500L))
        }
    }
    BoxWithConstraints(modifier) {
        val viewport = maxHeight
        LaunchedEffect(index, lines) { listState.animateScrollToItem(index.coerceAtLeast(0)) }
        LazyColumn(
            state = listState, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = viewport * 0.36f, bottom = viewport * 0.6f, end = 40.dp),
            verticalArrangement = Arrangement.spacedBy(if (landscape) 18.dp else 14.dp),
        ) {
            itemsIndexed(lines) { i, line -> LyricRow(line.text, (i - index).coerceIn(-6, 6), if (landscape) 42.sp else 36.sp, pal.text) }
        }
    }
}

@Composable
private fun LyricRow(text: String, dist: Int, size: TextUnit, base: Color) {
    if (text.isEmpty()) { Spacer(Modifier.height(size.value.dp)); return }
    val alpha = when {
        dist == 0 -> 1f
        dist > 0 -> (0.62f - 0.08f * (dist - 1)).coerceAtLeast(0.30f)
        else -> (0.42f - 0.06f * (-dist - 1)).coerceAtLeast(0.22f)
    }
    val color by animateColorAsState(base.copy(alpha = alpha), tween(280), label = "line")
    Text(text, style = lyricStyle(text, size), color = color, modifier = Modifier.fillMaxWidth())
}

/** Plain lyrics (or synced ones whose position cannot be trusted): one block, scrolled by hand. */
@Composable
private fun PlainLyrics(lyrics: Lyrics, landscape: Boolean, modifier: Modifier) {
    val pal = LocalPalette.current
    val lines = remember(lyrics) { lyrics.plainLines() }
    LazyColumn(modifier, contentPadding = PaddingValues(top = 24.dp, bottom = 96.dp, end = 40.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        itemsIndexed(lines) { _, t ->
            if (t.isBlank()) Spacer(Modifier.height(18.dp))
            else Text(t, style = lyricStyle(t, if (landscape) 32.sp else 28.sp), color = pal.text.copy(alpha = 0.88f), modifier = Modifier.fillMaxWidth())
        }
    }
}
