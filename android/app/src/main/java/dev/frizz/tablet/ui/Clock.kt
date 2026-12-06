package dev.frizz.tablet.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import kotlinx.coroutines.delay
import java.time.ZonedDateTime

/** Re-emits the current time once per minute, aligned to the minute boundary (so an idle clock costs ~nothing). */
@Composable
fun rememberMinute(): State<ZonedDateTime> {
    val st = remember { mutableStateOf(ZonedDateTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            val now = ZonedDateTime.now()
            st.value = now
            delay(60_000L - (now.second * 1000L + now.nano / 1_000_000L) + 30)
        }
    }
    return st
}

fun greeting(hour: Int) = when (hour) {
    in 5..11 -> "Good morning"
    in 12..16 -> "Good afternoon"
    in 17..21 -> "Good evening"
    else -> "Good night"
}

fun clockChars(t: ZonedDateTime, use24h: Boolean): String {
    val h = if (use24h) t.hour else (t.hour % 12).let { if (it == 0) 12 else it }
    return (if (use24h) "%02d".format(h) else h.toString()) + ":" + "%02d".format(t.minute)
}

/**
 * Big thin clock. Every glyph sits in a fixed-width cell (tabular figures by construction), so the clock never
 * jitters sideways when digits change, whatever the font's own digit widths are.
 */
@Composable
fun BigClock(text: String, fontSize: TextUnit, color: Color, weight: FontWeight = FontWeight.ExtraLight, modifier: Modifier = Modifier) {
    val d = LocalDensity.current
    val digitW = with(d) { (fontSize * 0.60f).toDp() }
    val colonW = with(d) { (fontSize * 0.26f).toDp() }
    val style = TextStyle(
        fontFamily = Manrope, fontWeight = weight, fontSize = fontSize, color = color, textAlign = TextAlign.Center,
        lineHeight = fontSize * 1.0f, letterSpacing = 0.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
    )
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        text.forEach { ch ->
            Box(Modifier.width(if (ch == ':') colonW else digitW), contentAlignment = Alignment.Center) {
                Text(ch.toString(), style = style, maxLines = 1, softWrap = false,
                    modifier = if (ch == ':') Modifier.offset(y = with(d) { (-fontSize * 0.04f).toDp() }) else Modifier)
            }
        }
    }
}
