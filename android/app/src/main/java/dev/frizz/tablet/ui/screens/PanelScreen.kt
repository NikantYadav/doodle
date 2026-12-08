package dev.frizz.tablet.ui.screens

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import dev.frizz.tablet.net.Panel
import dev.frizz.tablet.net.PanelItem
import dev.frizz.tablet.net.PanelParsing
import dev.frizz.tablet.net.PanelSection
import dev.frizz.tablet.net.SectionKind
import dev.frizz.tablet.service.Screen
import dev.frizz.tablet.service.UiHandler
import dev.frizz.tablet.service.UiState
import dev.frizz.tablet.ui.ItemIcon
import dev.frizz.tablet.ui.LocalPalette
import java.util.Locale

/** Rough height of a section, to balance the two columns of the landscape layout. */
fun sectionWeight(s: PanelSection): Int = 2 + when (s.kind) {
    SectionKind.TEXT -> s.text.length / 70 + 1
    SectionKind.IMAGE -> 8
    SectionKind.STATS -> (s.items.size + 2) / 3 * 2
    SectionKind.ACTIONS -> (s.items.size + 3) / 4 * 2
    SectionKind.HERO -> 5
    SectionKind.TILES -> 5
    SectionKind.COMPARE -> 8
    SectionKind.TABLE -> s.items.size
    else -> s.items.size * 2 + (if (s.text.isNotEmpty()) s.text.length / 70 + 1 else 0)
}

/** Greedy balance: each section goes to the lighter column, in reading order. */
fun splitColumns(sections: List<PanelSection>, columns: Int): List<List<PanelSection>> {
    if (columns <= 1) return listOf(sections)
    val cols = List(columns) { mutableListOf<PanelSection>() }; val w = IntArray(columns)
    sections.forEach { s -> val i = w.indices.minByOrNull { w[it] }!!; cols[i] += s; w[i] += sectionWeight(s) }
    return cols
}

/** One line for the compact home card. */
fun panelSummary(p: Panel): String {
    if (p.subtitle.isNotBlank()) return p.subtitle
    for (s in p.sections) when (s.kind) {
        SectionKind.CHECKLIST -> if (s.items.isNotEmpty()) return "${s.items.count { it.done }} of ${s.items.size} done"
        SectionKind.STATS -> s.items.firstOrNull()?.let { return listOf(it.value.ifBlank { it.number?.let(::fmtNum).orEmpty() }, it.title).filter { x -> x.isNotBlank() }.joinToString("  ") }
        SectionKind.TEXT -> if (s.text.isNotBlank()) return s.text
        SectionKind.HERO -> s.items.firstOrNull()?.let { return listOf(it.value, it.title).filter { x -> x.isNotBlank() }.joinToString("  ") }
        else -> s.items.firstOrNull { it.title.isNotBlank() }?.let { return it.title }
    }
    return ""
}

/** 0..1 for the mini bar on a compact card, or null. */
fun panelFraction(p: Panel): Float? {
    p.sections.firstOrNull { it.kind == SectionKind.CHECKLIST && it.items.isNotEmpty() }?.let { s -> return s.items.count { it.done }.toFloat() / s.items.size }
    p.sections.firstOrNull { it.kind == SectionKind.PROGRESS && it.items.isNotEmpty() }?.let { s -> return PanelParsing.fraction(s.items[0], 0.0) }
    return null
}

fun fmtNum(d: Double): String = if (d == Math.rint(d) && kotlin.math.abs(d) < 1e12) d.toLong().toString() else String.format(Locale.US, "%.1f", d)

private fun PanelItem.shownValue(): String = value.ifBlank { number?.let { n -> max?.takeIf { it > 0 }?.let { m -> "${fmtNum(n)} / ${fmtNum(m)}" } ?: fmtNum(n) }.orEmpty() }

@Composable
fun PanelScreen(sc: Screen.PanelView, ui: UiState, handler: UiHandler?) {
    val pal = LocalPalette.current
    val p = sc.panel
    val accent = accentColor(p.accent, pal.isLight)
    ScreenChrome(title = p.title, ui = ui, onClose = { handler?.dismissScreen() }) {
        PanelContent(p, sc.updatedAt, handler, Modifier.fillMaxSize(), accent)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PanelContent(p: Panel, updatedAt: Long, handler: UiHandler?, modifier: Modifier = Modifier, accent: Color = accentColor(p.accent, LocalPalette.current.isLight)) {
    val pal = LocalPalette.current
    val flash = remember(p.id) { Animatable(0f) }
    LaunchedEffect(updatedAt) { if (updatedAt > 0) { flash.snapTo(1f); flash.animateTo(0f, tween(1500)) } }
    BoxWithConstraints(modifier.background(Brush.verticalGradient(listOf(accent.copy(alpha = if (pal.isLight) 0.10f else 0.14f), Color.Transparent), endY = 700f))) {
        val cols = if (maxWidth > 1000.dp) 2 else 1
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = if (cols == 2) 40.dp else 24.dp, vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(6.dp).height(44.dp).clip(RoundedCornerShape(3.dp)).background(accent))
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Crossfade(p.title, label = "ptitle") { Text(it, fontSize = 40.sp, fontWeight = FontWeight.Bold, color = pal.text, lineHeight = 46.sp) }
                        if (p.subtitle.isNotBlank()) Crossfade(p.subtitle, label = "psub") { Text(it, fontSize = 20.sp, color = pal.textDim) }
                    }
                }
            }
            // No IntrinsicSize here: sections may contain BoxWithConstraints (stats), which crashes on intrinsic measurement.
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.fillMaxWidth()) {
                splitColumns(p.sections, cols).forEach { colSections ->
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        colSections.forEach { s ->
                            androidx.compose.runtime.key(s.srcIndex) { SectionCard(p.id, s, accent, flash.value, handler) }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** One section as a quiet card (a hero has no card: its big number sits straight on the screen). Shared by answers, sheets and the full view. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SectionCard(panelId: String, s: PanelSection, accent: Color, flash: Float, handler: UiHandler?) {
    val pal = LocalPalette.current
    val shape = RoundedCornerShape(26.dp)
    if (s.kind == SectionKind.HERO) { HeroBlock(s, accent, handler); return }
    // tiles and options are cards themselves: no card around a card
    if (s.kind == SectionKind.TILES || s.kind == SectionKind.COMPARE) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (s.title.isNotBlank()) Text(s.title.uppercase(), fontSize = 14.sp, letterSpacing = 2.2.sp, fontWeight = FontWeight.SemiBold, color = accent, modifier = Modifier.padding(start = 8.dp))
            if (s.kind == SectionKind.TILES) TilesRow(s, accent, handler) else CompareView(s, accent, handler)
        }
        return
    }
    Box(
        Modifier.fillMaxWidth().clip(shape).background(pal.glass)
            .then(if (flash > 0.01f) Modifier.border(2.dp, accent.copy(alpha = 0.85f * flash), shape) else Modifier)
            .animateContentSize(tween(350)),
    ) {
        Column(Modifier.padding(26.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (s.title.isNotBlank()) Text(s.title.uppercase(), fontSize = 14.sp, letterSpacing = 2.2.sp, fontWeight = FontWeight.SemiBold, color = accent)
            when (s.kind) {
                SectionKind.TEXT -> Text(s.text.ifBlank { s.items.joinToString("\n\n") { it.title } }, fontSize = 22.sp, lineHeight = 33.sp, color = pal.text)
                SectionKind.LIST -> {
                    if (s.text.isNotBlank()) Text(s.text, fontSize = 18.sp, color = pal.textDim)
                    s.items.forEach { ListRow(it, accent, handler) }
                }
                SectionKind.CHECKLIST -> {
                    s.items.forEach { it2 -> CheckRow(it2, accent) { handler?.checkItem(panelId, s.srcIndex, it2.srcIndex, !it2.done) } }
                }
                SectionKind.STATS -> StatsGrid(s, accent, handler)
                SectionKind.TABLE -> TableView(s, accent, handler)
                SectionKind.PROGRESS -> s.items.forEach { ProgressRow(it, accent, 0.0, false) }
                SectionKind.BARS -> {
                    val scale = s.items.maxOfOrNull { it.number ?: 0.0 } ?: 0.0
                    s.items.forEach { ProgressRow(it, accent, scale, true) }
                }
                SectionKind.TIMELINE -> s.items.forEachIndexed { i, it2 -> TimelineRow(it2, accent, i == 0, i == s.items.lastIndex, handler) }
                SectionKind.STEPS -> s.items.forEachIndexed { i, it2 -> StepRow(i + 1, it2, accent, i == s.items.lastIndex, handler) }
                SectionKind.IMAGE -> {
                    if (s.image.isNotBlank()) AsyncImage(s.image, null, contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(18.dp)).background(pal.control))
                    val cap = s.text.ifBlank { s.items.firstOrNull()?.title.orEmpty() }
                    if (cap.isNotBlank()) Text(cap, fontSize = 18.sp, color = pal.textDim)
                }
                SectionKind.TILES -> TilesRow(s, accent, handler)
                SectionKind.COMPARE -> CompareView(s, accent, handler)
                SectionKind.HERO -> {}
                SectionKind.ACTIONS -> FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    s.items.forEach { ActionPill(it, accent, handler) }
                }
            }
        }
    }
}

@Composable
private fun sayable(item: PanelItem, handler: UiHandler?): Modifier =
    if (item.say.isNotBlank()) Modifier.clip(RoundedCornerShape(14.dp)).clickable { handler?.say(item.say) } else Modifier

@Composable
private fun ListRow(it: PanelItem, accent: Color, handler: UiHandler?) {
    val pal = LocalPalette.current
    Row(Modifier.fillMaxWidth().then(sayable(it, handler)).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(accent))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(it.title, fontSize = 22.sp, fontWeight = FontWeight.Medium, color = pal.text)
            if (it.detail.isNotBlank()) Text(it.detail, fontSize = 17.sp, color = pal.textDim, lineHeight = 24.sp)
        }
        val v = it.shownValue()
        if (v.isNotBlank()) { Spacer(Modifier.width(12.dp)); Text(v, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = accent) }
        if (it.say.isNotBlank()) { Spacer(Modifier.width(12.dp)); Text("›", fontSize = 28.sp, color = pal.textFaint) }
    }
}

@Composable
private fun CheckRow(it: PanelItem, accent: Color, onToggle: () -> Unit) {
    val pal = LocalPalette.current
    val fill by animateColorAsState(if (it.done) accent else Color.Transparent, tween(250), label = "chk")
    val textColor by animateColorAsState(if (it.done) pal.textDim else pal.text, tween(250), label = "chkt")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onToggle).heightIn(min = 56.dp).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(fill).border(2.dp, if (it.done) accent else pal.textFaint, CircleShape), contentAlignment = Alignment.Center) {
            if (it.done) Canvas(Modifier.size(18.dp)) {
                val s = size.minDimension; val sw = s * 0.16f; val c = if (pal.isLight) Color.White else Color(0xFF08100F)
                drawLine(c, Offset(s * 0.1f, s * 0.55f), Offset(s * 0.4f, s * 0.85f), sw, StrokeCap.Round)
                drawLine(c, Offset(s * 0.4f, s * 0.85f), Offset(s * 0.92f, s * 0.2f), sw, StrokeCap.Round)
            }
        }
        Spacer(Modifier.width(18.dp))
        Column(Modifier.weight(1f)) {
            Text(it.title, fontSize = 22.sp, color = textColor, fontWeight = FontWeight.Medium, textDecoration = if (it.done) TextDecoration.LineThrough else null)
            if (it.detail.isNotBlank()) Text(it.detail, fontSize = 16.sp, color = pal.textDim)
        }
        val v = it.shownValue(); if (v.isNotBlank()) Text(v, fontSize = 18.sp, color = pal.textDim)
    }
}

@Composable
private fun StatsGrid(s: PanelSection, accent: Color, handler: UiHandler?) {
    val pal = LocalPalette.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val per = (maxWidth / 190.dp).toInt().coerceIn(1, 4).coerceAtMost(s.items.size.coerceAtLeast(1))
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            s.items.chunked(per).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    row.forEach { it ->
                        Column(
                            Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(20.dp)).background(accent.copy(alpha = if (pal.isLight) 0.10f else 0.13f))
                                .then(sayable(it, handler)).padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Crossfade(it.shownValue().ifBlank { "–" }, label = "stat") { v -> Text(v, fontSize = 38.sp, fontWeight = FontWeight.Light, color = pal.text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            Text(it.title, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = accent, maxLines = 2)
                            if (it.detail.isNotBlank()) Text(it.detail, fontSize = 15.sp, color = pal.textDim, maxLines = 2)
                        }
                    }
                    repeat(per - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun TableView(s: PanelSection, accent: Color, handler: UiHandler?) {
    val pal = LocalPalette.current
    val rows = s.items.map { it to it.cells.ifEmpty { listOf(it.title, it.value).filter { c -> c.isNotBlank() } } }
    val n = maxOf(s.columns.size, rows.maxOfOrNull { it.second.size } ?: 0).coerceAtLeast(1)
    Column {
        if (s.columns.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            for (i in 0 until n) Text(s.columns.getOrElse(i) { "" }.uppercase(), fontSize = 13.sp, letterSpacing = 1.4.sp, fontWeight = FontWeight.SemiBold, color = accent,
                modifier = Modifier.weight(1f), textAlign = if (i == 0) TextAlign.Start else TextAlign.End, maxLines = 1)
        }
        rows.forEachIndexed { r, (item, cells) ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (r % 2 == 0) pal.control else Color.Transparent)
                .then(sayable(item, handler)).padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                for (i in 0 until n) Text(cells.getOrElse(i) { "" }, fontSize = 19.sp, color = if (i == 0) pal.text else pal.textDim, fontWeight = if (i == 0) FontWeight.Medium else FontWeight.Normal,
                    modifier = Modifier.weight(1f), textAlign = if (i == 0) TextAlign.Start else TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ProgressRow(it: PanelItem, accent: Color, scale: Double, bars: Boolean) {
    val pal = LocalPalette.current
    val target = PanelParsing.fraction(it, scale)
    val frac by animateFloatAsState(target, tween(700), label = "frac")
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(it.title, fontSize = 20.sp, fontWeight = FontWeight.Medium, color = pal.text, modifier = Modifier.weight(1f), maxLines = 2)
            Crossfade(it.shownValue(), label = "pv") { v -> Text(v, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = accent) }
        }
        Box(Modifier.fillMaxWidth().height(if (bars) 18.dp else 14.dp).clip(RoundedCornerShape(9.dp)).background(accent.copy(alpha = 0.16f))) {
            Box(Modifier.fillMaxWidth(frac).fillMaxHeight().clip(RoundedCornerShape(9.dp)).background(Brush.horizontalGradient(listOf(accent.copy(alpha = 0.75f), accent))))
        }
        if (it.detail.isNotBlank()) Text(it.detail, fontSize = 15.sp, color = pal.textDim)
    }
}

@Composable
private fun TimelineRow(it: PanelItem, accent: Color, first: Boolean, last: Boolean, handler: UiHandler?) {
    val pal = LocalPalette.current
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).then(sayable(it, handler))) {
        Text(it.value, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = accent, textAlign = TextAlign.End, modifier = Modifier.width(92.dp).padding(top = 3.dp), maxLines = 2)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.width(18.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.width(2.dp).height(10.dp).background(if (first) Color.Transparent else accent.copy(alpha = 0.4f)))
            Box(Modifier.size(14.dp).clip(CircleShape).background(accent))
            Box(Modifier.width(2.dp).weight(1f).background(if (last) Color.Transparent else accent.copy(alpha = 0.4f)))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(bottom = 18.dp)) {
            Text(it.title, fontSize = 21.sp, fontWeight = FontWeight.Medium, color = pal.text)
            if (it.detail.isNotBlank()) Text(it.detail, fontSize = 17.sp, color = pal.textDim, lineHeight = 24.sp)
        }
    }
}

@Composable
private fun StepRow(n: Int, it: PanelItem, accent: Color, last: Boolean, handler: UiHandler?) {
    val pal = LocalPalette.current
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).then(sayable(it, handler))) {
        Column(Modifier.width(44.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(accent), contentAlignment = Alignment.Center) {
                Text("$n", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = if (pal.isLight) Color.White else Color(0xFF08100F))
            }
            if (!last) Box(Modifier.width(2.dp).weight(1f).background(accent.copy(alpha = 0.35f)))
        }
        Spacer(Modifier.width(18.dp))
        Column(Modifier.weight(1f).padding(top = 6.dp, bottom = 18.dp)) {
            Text(it.title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = pal.text)
            if (it.detail.isNotBlank()) Text(it.detail, fontSize = 18.sp, color = pal.textDim, lineHeight = 26.sp)
        }
    }
}

@Composable
private fun ActionPill(it: PanelItem, accent: Color, handler: UiHandler?) {
    val pal = LocalPalette.current
    Box(
        Modifier.heightIn(min = 56.dp).clip(RoundedCornerShape(28.dp)).background(accent).clickable(enabled = it.say.isNotBlank()) { handler?.say(it.say) }.padding(horizontal = 26.dp),
        contentAlignment = Alignment.Center,
    ) { Text(it.title.ifBlank { it.say }, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = if (pal.isLight) Color.White else Color(0xFF08100F), maxLines = 1) }
}

/** One large value (the first item): "21°", a caption, a small line and an optional icon. */
@Composable
private fun HeroBlock(s: PanelSection, accent: Color, handler: UiHandler?) {
    val pal = LocalPalette.current
    val it = s.items.firstOrNull() ?: return
    val v = it.shownValue().ifBlank { it.title }
    val size = when { v.length <= 5 -> 104.sp; v.length <= 9 -> 76.sp; else -> 56.sp }
    Row(Modifier.fillMaxWidth().then(sayable(it, handler)).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        it.icon?.let { ic -> ItemIcon(ic, 104.dp); Spacer(Modifier.width(24.dp)) }
        Column(Modifier.weight(1f)) {
            if (s.title.isNotBlank()) Text(s.title.uppercase(), fontSize = 14.sp, letterSpacing = 2.2.sp, fontWeight = FontWeight.SemiBold, color = accent)
            Crossfade(v, label = "hero") { x -> Text(x, fontSize = size, fontWeight = FontWeight.Light, color = pal.text, maxLines = 1, lineHeight = size) }
            if (it.value.isNotBlank() && it.title.isNotBlank()) Text(it.title, fontSize = 30.sp, fontWeight = FontWeight.Medium, color = pal.text, maxLines = 2)
            if (it.detail.isNotBlank()) Text(it.detail, fontSize = 22.sp, color = pal.textDim, maxLines = 2, lineHeight = 30.sp)
        }
    }
}

/** A horizontal row of small tiles (a forecast): title, icon, value, detail. Scrolls sideways when they would get too narrow. */
@Composable
private fun TilesRow(s: PanelSection, accent: Color, handler: UiHandler?) {
    val items = s.items.take(8)
    if (items.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth / items.size >= 104.dp) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            items.forEach { Tile(it, accent, handler, Modifier.weight(1f)) }
        } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
            items.forEach { Tile(it, accent, handler, Modifier.width(112.dp)) }
        }
    }
}

@Composable
private fun Tile(it: PanelItem, accent: Color, handler: UiHandler?, modifier: Modifier) {
    val pal = LocalPalette.current
    Column(
        modifier.clip(RoundedCornerShape(20.dp)).background(accent.copy(alpha = if (pal.isLight) 0.10f else 0.13f)).then(sayable(it, handler)).padding(horizontal = 6.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(it.title, fontSize = 19.sp, fontWeight = FontWeight.Medium, color = pal.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        it.icon?.let { ic -> ItemIcon(ic, 52.dp) }
        Text(it.shownValue(), fontSize = 30.sp, fontWeight = FontWeight.Medium, color = pal.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (it.detail.isNotBlank()) Text(it.detail, fontSize = 16.sp, color = pal.textDim, maxLines = 2, textAlign = TextAlign.Center, lineHeight = 21.sp)
    }
}

/** 2 to 4 options side by side (2x2 or stacked when narrow): option, headline, then its points labelled by `columns`. */
@Composable
private fun CompareView(s: PanelSection, accent: Color, handler: UiHandler?) {
    val items = s.items.take(4)
    if (items.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val perRow = when { maxWidth >= 190.dp * items.size -> items.size; maxWidth >= 380.dp -> 2; else -> 1 }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items.chunked(perRow).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { Option(it, s.columns, accent, handler, Modifier.weight(1f).fillMaxHeight()) }
                    repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun Option(it: PanelItem, labels: List<String>, accent: Color, handler: UiHandler?, modifier: Modifier) {
    val pal = LocalPalette.current
    Column(modifier.clip(RoundedCornerShape(22.dp)).background(pal.control).then(sayable(it, handler)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(it.title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = accent, maxLines = 2)
        val head = it.shownValue()
        if (head.isNotBlank()) Text(head, fontSize = 34.sp, fontWeight = FontWeight.Light, color = pal.text, maxLines = 2, lineHeight = 40.sp)
        if (it.detail.isNotBlank()) Text(it.detail, fontSize = 17.sp, color = pal.textDim, maxLines = 2)
        it.cells.forEachIndexed { i, c ->
            Column(Modifier.padding(top = 4.dp)) {
                labels.getOrNull(i)?.takeIf { l -> l.isNotBlank() }?.let { l -> Text(l.uppercase(), fontSize = 13.sp, letterSpacing = 1.4.sp, fontWeight = FontWeight.SemiBold, color = pal.textDim, maxLines = 1) }
                Text(c, fontSize = 20.sp, color = pal.text, lineHeight = 26.sp)
            }
        }
    }
}
