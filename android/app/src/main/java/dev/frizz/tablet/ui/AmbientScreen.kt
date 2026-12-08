package dev.frizz.tablet.ui

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.detectTapGestures
import dev.frizz.tablet.data.ClockPosition
import dev.frizz.tablet.data.ClockSize
import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.net.WeatherParsing
import dev.frizz.tablet.service.Answer
import dev.frizz.tablet.service.AnswerLogic
import dev.frizz.tablet.service.Phase
import dev.frizz.tablet.service.UiBus
import dev.frizz.tablet.service.UiState
import dev.frizz.tablet.service.Weather
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun phaseLabel(s: UiState): String = when (s.phase) {
    Phase.IDLE -> if (s.wakeWordActive && s.wakeWordLabel.isNotBlank()) "Say “${s.wakeWordLabel}”" else "Tap to talk"
    Phase.CONNECTING -> "Connecting…"
    Phase.LISTENING -> "Listening"
    Phase.THINKING -> "Thinking"
    Phase.SPEAKING -> "Speaking"
    Phase.ERROR -> s.error ?: "Something went wrong"
}

/** Keeps the last [n] chars of streaming text (cut at a word boundary) so long answers never overflow the screen. */
fun tailText(t: String, n: Int): String {
    val s = t.trim()
    if (s.length <= n) return s
    val cut = s.length - n
    val sp = s.indexOf(' ', cut)
    return "…" + (if (sp in 0 until s.length - 1) s.substring(sp + 1) else s.substring(cut))
}

private val driftPts = listOf(0f to 0f, 10f to -6f, -8f to 8f, 6f to 10f, -10f to -4f, 12f to 6f, -6f to -10f, 4f to -12f)

/** Burn-in protection: every few minutes the clock block eases to a new spot a few dp away (slow, invisible motion). */
@Composable
private fun Modifier.burnInDrift(minute: ZonedDateTime): Modifier {
    val idx = (((minute.toEpochSecond() / 60) / 4) * 5 % driftPts.size).toInt()
    val (tx, ty) = driftPts[idx]
    val dx = animateFloatAsState(tx, tween(45_000), label = "dx")
    val dy = animateFloatAsState(ty, tween(45_000), label = "dy")
    return graphicsLayer { translationX = dx.value * density; translationY = dy.value * density }
}

/** Mood colour of the answer on screen (null = none); the orb reads it. */
val LocalMoodTint = androidx.compose.runtime.compositionLocalOf<Color?> { null }

@Composable
fun AmbientScreen(
    state: UiState,
    settings: Settings,
    onTap: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismissAlarm: () -> Unit,
) {
    val pal = LocalPalette.current
    val minute by rememberMinute()
    val alertShown = state.alarmRinging || state.reminder != null
    val converse = state.phase != Phase.IDLE
    val answer = state.answer
    val hasElements = answer?.panel != null
    val mood = AnswerLogic.effectiveMood(answer, state.phase)
    val moodTint = MoodColors.tint(mood, pal.isLight)
    // keeps the elements drawn while the layout fades back to the plain screen
    val lastAnswer = remember { arrayOfNulls<Answer>(1) }
    if (answer?.panel != null) lastAnswer[0] = answer

    BoxWithConstraints(Modifier.fillMaxSize().background(pal.bg)) {
        val landscape = maxWidth > maxHeight
        val np = state.card?.takeIf { it.type == "now_playing" }
        val tint by rememberAlbumTint(np?.image)
        // Album tint only when no mood is on screen.
        AuroraBackground(moodOf(state.phase), tint = if (!converse && np != null && moodTint == null) tint else null, animate = true, moodTint = moodTint)

        CompositionLocalProvider(LocalMoodTint provides moodTint) {
            Column(Modifier.fillMaxSize()) {
                StatusRow(state, onOpenSettings)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    AnimatedContent(
                        targetState = hasElements,
                        transitionSpec = { fadeIn(tween(450)) togetherWith fadeOut(tween(300)) },
                        label = "answer",
                    ) { withElements ->
                        val shown = lastAnswer[0]
                        if (withElements && shown != null) {
                            // ONE composition for talking and idle: the elements keep their place and scroll position, only orb/clock resize.
                            val live = state.answer?.takeIf { it.panel != null } ?: shown
                            if (landscape) AnswerLandscape(state, live, settings, minute, onTap, onOpenSettings)
                            else AnswerPortrait(state, live, settings, minute, onTap, onOpenSettings)
                        } else AnimatedContent(
                            targetState = converse,
                            transitionSpec = { fadeIn(tween(500)) togetherWith fadeOut(tween(350)) },
                            label = "mode",
                        ) { talking ->
                            if (talking) {
                                if (landscape) ConversationLandscape(state, settings, minute, onTap, onOpenSettings)
                                else ConversationPortrait(state, settings, minute, onTap, onOpenSettings)
                            } else {
                                if (landscape) HomeLandscape(state, settings, minute, onTap, onOpenSettings)
                                else HomePortrait(state, settings, minute, onTap, onOpenSettings)
                            }
                        }
                    }
                }
            }
        }

        dev.frizz.tablet.ui.screens.LyricsOverlay(allowed = !converse && !alertShown && !hasElements, offsetMs = settings.lyricsOffsetMs)

        AnimatedVisibility(alertShown, enter = fadeIn(tween(350)), exit = fadeOut(tween(300))) {
            AlertOverlay(
                title = if (state.reminder != null) "Reminder" else "Timer done",
                text = state.reminder ?: state.card?.subtitle ?: "Your timer is finished",
                onDismiss = onDismissAlarm,
            )
        }
    }
}

// ---- home --------------------------------------------------------------------------------------------

private fun alignOf(p: ClockPosition): Alignment.Horizontal = when (p) {
    ClockPosition.LEFT -> Alignment.Start; ClockPosition.CENTER -> Alignment.CenterHorizontally; ClockPosition.RIGHT -> Alignment.End
}

/** [clockSize] in sp; greeting and date scale with it and drop out when it is small. */
@Composable
private fun ClockBlock(minute: ZonedDateTime, settings: Settings, clockSize: Float, align: Alignment.Horizontal, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    val look = settings.home
    val date = remember(minute.toLocalDate()) { minute.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.getDefault())) }
    val showGreeting = look.greeting && clockSize >= 120f
    val showDate = look.date && clockSize >= 60f
    Column(modifier.burnInDrift(minute), horizontalAlignment = align) {
        if (showGreeting) {
            Text(greeting(minute.hour), fontSize = (clockSize * 0.134f).coerceIn(22f, 36f).sp, fontWeight = FontWeight.Medium, color = pal.textDim)
            Spacer(Modifier.height(4.dp))
        }
        Row(verticalAlignment = Alignment.Bottom) {
            BigClock(clockChars(minute, settings.use24h), clockSize.sp, pal.text)
            if (!settings.use24h) Text(if (minute.hour < 12) "AM" else "PM", fontSize = (clockSize / 6).sp, fontWeight = FontWeight.Light,
                color = pal.textDim, modifier = Modifier.padding(start = 12.dp, bottom = (clockSize / 8).dp))
        }
        if (showDate) Text(date, fontSize = (clockSize * 0.152f).coerceIn(22f, 38f).sp, fontWeight = FontWeight.Light, color = pal.textDim, modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun WeatherGlance(w: Weather, compact: Boolean, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    val kind = WeatherParsing.kind(w.condition)
    Glass(modifier, corner = if (compact) 50.dp else 28.dp) {
        Row(Modifier.padding(horizontal = if (compact) 24.dp else 24.dp, vertical = if (compact) 12.dp else 18.dp), verticalAlignment = Alignment.CenterVertically) {
            WeatherIcon(kind, if (compact) 56.dp else 76.dp)
            Spacer(Modifier.width(16.dp))
            Text("${w.tempC}°", fontSize = if (compact) 44.sp else 64.sp, fontWeight = FontWeight.Light, color = pal.text)
            Spacer(Modifier.width(18.dp))
            Column {
                Text(w.condition.replaceFirstChar { it.uppercase() }, fontSize = 22.sp, fontWeight = FontWeight.Medium, color = pal.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val hl = if (w.highC != null && w.lowC != null) "H ${w.highC}°  L ${w.lowC}°" else ""
                val sub = listOf(hl.takeIf { it.isNotEmpty() }, w.location.takeIf { it.isNotBlank() && it != "home" && it.length <= 12 }).filterNotNull().joinToString("  ·  ")
                if (sub.isNotEmpty()) Text(sub, fontSize = 17.sp, color = pal.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun TimersAndCard(state: UiState, large: Boolean, modifier: Modifier = Modifier) {
    Column(modifier.animateContentSize(tween(350)), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val hasCard = state.card != null
        if (!hasCard) state.timers.firstOrNull()?.let { TimerCard(it, ring = if (large) 168.dp else 124.dp) }
        CardSlot(state.card, large = large)
        val chips = if (hasCard) state.timers else state.timers.drop(1)
        if (chips.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { chips.take(3).forEach { TimerChip(it) } }
    }
}

@Composable
private fun OrbButton(state: UiState, size: Dp, onTap: () -> Unit, onLong: () -> Unit) {
    val tap by rememberUpdatedState(onTap)
    val long by rememberUpdatedState(onLong)
    val tint = LocalMoodTint.current
    Box(
        Modifier.size(size).clip(CircleShape).pointerInput(Unit) { detectTapGestures(onTap = { tap() }, onLongPress = { long() }) },
        contentAlignment = Alignment.Center,
    ) { Orb(state.phase, size, tint = tint) }
}

@Composable
private fun HomeLandscape(state: UiState, settings: Settings, minute: ZonedDateTime, onTap: () -> Unit, onLong: () -> Unit) {
    val pal = LocalPalette.current
    val look = settings.home
    val mirrored = look.position == ClockPosition.RIGHT
    Row(Modifier.fillMaxSize().padding(horizontal = 72.dp, vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(56.dp)) {
        @Composable fun clockSide(m: Modifier) = Column(m.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = alignOf(look.position)) {
            if (look.clock != ClockSize.HIDDEN) ClockBlock(minute, settings, clockSize = 224f * look.clock.scale, align = alignOf(look.position))
            TodayCard(state, settings, minute, Modifier.padding(top = 24.dp).widthIn(max = 620.dp).fillMaxWidth())
            if (look.pinned && state.pinnedPanels.isNotEmpty()) {
                Spacer(Modifier.height(28.dp))
                PinnedRow(state)
            }
        }
        @Composable fun orbSide(m: Modifier) = Column(m.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
            OrbButton(state, 200.dp, onTap, onLong)
            Text(phaseLabel(state), fontSize = 20.sp, color = pal.textDim, textAlign = TextAlign.Center, maxLines = 2)
            if (look.weather) state.weather?.let { WeatherGlance(it, compact = false, modifier = Modifier.fillMaxWidth()) }
            TimersAndCard(state, large = false)
        }
        if (mirrored) { orbSide(Modifier.weight(0.9f)); clockSide(Modifier.weight(1.2f)) }
        else { clockSide(Modifier.weight(1.2f)); orbSide(Modifier.width(440.dp)) }
    }
}

@Composable
private fun HomePortrait(state: UiState, settings: Settings, minute: ZonedDateTime, onTap: () -> Unit, onLong: () -> Unit) {
    val pal = LocalPalette.current
    val look = settings.home
    val align = alignOf(look.position)
    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(0.5f))
        Column(Modifier.fillMaxWidth(), horizontalAlignment = align) {
            if (look.clock != ClockSize.HIDDEN) ClockBlock(minute, settings, clockSize = 188f * look.clock.scale, align = align)
            if (look.weather) state.weather?.let { Spacer(Modifier.height(24.dp)); WeatherGlance(it, compact = true) }
        }
        TodayCard(state, settings, minute, Modifier.padding(top = 24.dp).fillMaxWidth())
        Spacer(Modifier.weight(1f))
        if (look.pinned) {
            PinnedRow(state, Modifier.fillMaxWidth())
            Spacer(Modifier.height(if (state.pinnedPanels.isEmpty()) 0.dp else 16.dp))
        }
        OrbButton(state, 232.dp, onTap, onLong)
        Text(phaseLabel(state), fontSize = 22.sp, color = pal.textDim, textAlign = TextAlign.Center, maxLines = 2, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(28.dp))
        TimersAndCard(state, large = false, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(16.dp))
    }
}

// ---- conversation ------------------------------------------------------------------------------------

@Composable
private fun Transcript(state: UiState, center: Boolean, compact: Boolean = false) {
    val pal = LocalPalette.current
    val align = if (center) TextAlign.Center else TextAlign.Start
    Column(Modifier.fillMaxWidth().animateContentSize(tween(300)), horizontalAlignment = if (center) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp)) {
        AnimatedVisibility(state.inputText.isNotBlank() && !compact, enter = fadeIn(tween(350)) + expandVertically(), exit = fadeOut(tween(250))) {
            Text("“${tailText(state.inputText, 140)}”", fontSize = 28.sp, fontWeight = FontWeight.Normal, color = pal.textDim, textAlign = align, lineHeight = 38.sp)
        }
        AnimatedVisibility(state.outputText.isNotBlank(), enter = fadeIn(tween(500)) + expandVertically(tween(400)), exit = fadeOut(tween(250))) {
            if (compact) Text(tailText(state.outputText, 110), fontSize = 24.sp, fontWeight = FontWeight.Medium, color = pal.text, textAlign = align, lineHeight = 32.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
            else Text(tailText(state.outputText, 190), fontSize = 40.sp, fontWeight = FontWeight.Medium, color = pal.text, textAlign = align, lineHeight = 52.sp)
        }
    }
}

@Composable
private fun MiniClock(minute: ZonedDateTime, settings: Settings, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    if (settings.home.clock == ClockSize.HIDDEN) return
    Box(modifier.alpha(0.5f).burnInDrift(minute)) { BigClock(clockChars(minute, settings.use24h), 52.sp, pal.text, FontWeight.Light) }
}

@Composable
private fun ConversationLandscape(state: UiState, settings: Settings, minute: ZonedDateTime, onTap: () -> Unit, onLong: () -> Unit) {
    val pal = LocalPalette.current
    Box(Modifier.fillMaxSize()) {
        MiniClock(minute, settings, Modifier.align(Alignment.TopStart).padding(start = 72.dp, top = 8.dp))
        Row(Modifier.fillMaxSize().padding(horizontal = 72.dp, vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(40.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(0.9f), horizontalAlignment = Alignment.CenterHorizontally) {
                OrbButton(state, 400.dp, onTap, onLong)
                Text(phaseLabel(state), fontSize = 22.sp, letterSpacing = 1.sp, color = if (state.phase == Phase.ERROR) pal.danger else pal.textDim,
                    textAlign = TextAlign.Center, maxLines = 2, modifier = Modifier.padding(top = 4.dp))
            }
            Column(Modifier.weight(1.1f), verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically)) {
                if (state.phase != Phase.ERROR) Transcript(state, center = false)
                TimersAndCard(state, large = false)
            }
        }
    }
}

@Composable
private fun ConversationPortrait(state: UiState, settings: Settings, minute: ZonedDateTime, onTap: () -> Unit, onLong: () -> Unit) {
    val pal = LocalPalette.current
    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        MiniClock(minute, settings)
        Spacer(Modifier.weight(0.4f))
        OrbButton(state, 360.dp, onTap, onLong)
        Text(phaseLabel(state), fontSize = 22.sp, letterSpacing = 1.sp, color = if (state.phase == Phase.ERROR) pal.danger else pal.textDim,
            textAlign = TextAlign.Center, maxLines = 2, modifier = Modifier.padding(top = 4.dp))
        Spacer(Modifier.height(28.dp))
        if (state.phase != Phase.ERROR) Transcript(state, center = true)
        Spacer(Modifier.weight(1f))
        TimersAndCard(state, large = false)
        Spacer(Modifier.height(16.dp))
    }
}

// ---- answer elements ---------------------------------------------------------------------------------

/**
 * Landscape with elements: the elements take the main area, the orb column sits at the side (the home look's clock position
 * decides which side). Talking and idle are the SAME composition: the orb and the clock only resize, the elements stay put.
 */
@Composable
private fun AnswerLandscape(state: UiState, answer: Answer, settings: Settings, minute: ZonedDateTime, onTap: () -> Unit, onLong: () -> Unit) {
    val pal = LocalPalette.current
    val look = settings.home
    val converse = state.phase != Phase.IDLE
    val orb by animateDpAsState(if (converse) 250.dp else 176.dp, tween(550), label = "orb")
    val clock by animateFloatAsState(if (look.clock == ClockSize.HIDDEN) 0f else if (converse) 52f else 112f * look.clock.scale, tween(550), label = "clock")
    val clockAlpha by animateFloatAsState(if (converse) 0.5f else 1f, tween(550), label = "clockA")
    val mirrored = look.position == ClockPosition.RIGHT
    Row(Modifier.fillMaxSize().padding(horizontal = 56.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
        @Composable fun main(m: Modifier) = Column(m.fillMaxHeight()) {
            if (clock > 1f) ClockBlock(minute, settings, clock, alignOf(look.position), Modifier.fillMaxWidth().alpha(clockAlpha).padding(bottom = 6.dp))
            AnswerPane(answer, UiBus.handler, Modifier.weight(1f).fillMaxWidth())
        }
        @Composable fun side(m: Modifier) = Column(m.fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
            OrbButton(state, orb, onTap, onLong)
            Text(phaseLabel(state), fontSize = 20.sp, letterSpacing = 1.sp, color = if (state.phase == Phase.ERROR) pal.danger else pal.textDim, textAlign = TextAlign.Center, maxLines = 2)
            if (converse && state.phase != Phase.ERROR) Transcript(state, center = true, compact = true)
            if (!converse && look.weather) state.weather?.let { WeatherGlance(it, compact = true) }
            TimersAndCard(state, large = false)
        }
        if (mirrored) { side(Modifier.width(380.dp)); main(Modifier.weight(1f)) } else { main(Modifier.weight(1f)); side(Modifier.width(380.dp)) }
    }
}

/** Portrait with elements: the orb on top while talking (the clock takes that place on the home screen), the elements below. */
@Composable
private fun AnswerPortrait(state: UiState, answer: Answer, settings: Settings, minute: ZonedDateTime, onTap: () -> Unit, onLong: () -> Unit) {
    val pal = LocalPalette.current
    val look = settings.home
    val converse = state.phase != Phase.IDLE
    val orb by animateDpAsState(if (converse) 230.dp else 150.dp, tween(550), label = "orb")
    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.fillMaxWidth().animateContentSize(tween(450)), horizontalAlignment = Alignment.CenterHorizontally) {
            if (converse) {
                OrbButton(state, orb, onTap, onLong)
                Text(phaseLabel(state), fontSize = 20.sp, letterSpacing = 1.sp, color = if (state.phase == Phase.ERROR) pal.danger else pal.textDim, textAlign = TextAlign.Center, maxLines = 1)
                if (state.phase != Phase.ERROR) Box(Modifier.padding(top = 6.dp)) { Transcript(state, center = true, compact = true) }
            } else if (look.clock != ClockSize.HIDDEN) {
                ClockBlock(minute, settings, 88f * look.clock.scale, alignOf(look.position), Modifier.fillMaxWidth())
            }
        }
        Spacer(Modifier.height(10.dp))
        AnswerPane(answer, UiBus.handler, Modifier.weight(1f).fillMaxWidth())
        Spacer(Modifier.height(14.dp))
        Column(Modifier.fillMaxWidth().animateContentSize(tween(450)), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!converse) {
                OrbButton(state, orb, onTap, onLong)
                Text(phaseLabel(state), fontSize = 20.sp, color = pal.textDim, textAlign = TextAlign.Center, maxLines = 1)
                Spacer(Modifier.height(12.dp))
            }
            TimersAndCard(state, large = false, modifier = Modifier.fillMaxWidth())
        }
    }
}

// ---- status row / alert ------------------------------------------------------------------------

@Composable
private fun rememberBattery(): Pair<Int, Boolean> {
    val ctx = LocalContext.current
    var pct by remember { mutableIntStateOf(-1) }
    var charging by remember { mutableIntStateOf(1) }
    DisposableEffect(ctx) {
        fun read(i: Intent?) {
            i ?: return
            val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (l >= 0 && s > 0) pct = l * 100 / s
            charging = if (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) 1 else 0
        }
        val rx = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) = read(i) }
        read(ctx.registerReceiver(rx, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))
        onDispose { try { ctx.unregisterReceiver(rx) } catch (_: Exception) {} }
    }
    return pct to (charging == 1)
}

@Composable
private fun StatusRow(state: UiState, onOpenSettings: () -> Unit) {
    val pal = LocalPalette.current
    val (battery, charging) = rememberBattery()
    val hubColor = when (state.hubReachable) { true -> pal.ok; false -> pal.danger; null -> pal.textFaint }
    val micOn = state.phase == Phase.LISTENING
    val micColor = when { micOn -> pal.accent; state.wakeWordActive -> pal.textDim; else -> pal.textFaint }
    Row(Modifier.fillMaxWidth().padding(start = 48.dp, end = 24.dp, top = 12.dp).height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(hubColor))
        Spacer(Modifier.width(10.dp))
        Text(when (state.hubReachable) { true -> "Hub"; false -> "Hub offline"; null -> "Hub" }, fontSize = 16.sp, color = pal.textDim, fontWeight = FontWeight.Medium)
        Spacer(Modifier.width(28.dp))
        MicGlyph(micColor, 20.dp, slashed = !state.wakeWordActive && !micOn)
        Spacer(Modifier.width(8.dp))
        Text(
            when { micOn -> "Listening"; state.wakeWordActive -> state.wakeWordLabel.ifBlank { "Wake word" }; else -> "Tap to talk" },
            fontSize = 16.sp, color = pal.textDim, fontWeight = FontWeight.Medium,
        )
        if (battery in 0..100 && !charging) {
            Spacer(Modifier.width(28.dp))
            Text("$battery%", fontSize = 16.sp, color = if (battery <= 15) pal.danger else pal.textDim, fontWeight = FontWeight.Medium)
        }
        if (state.guest) {
            Spacer(Modifier.width(28.dp))
            GuestChip()
        }
        if (state.status.isNotBlank()) {
            Spacer(Modifier.width(28.dp))
            Text(state.status, fontSize = 15.sp, color = pal.warn, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        }
        Spacer(Modifier.weight(1f))
        Box(
            Modifier.size(56.dp).clip(CircleShape).clickable(onClick = onOpenSettings),
            contentAlignment = Alignment.Center,
        ) { GearGlyph(pal.textFaint, 26.dp) }
    }
}

@Composable
private fun AlertOverlay(title: String, text: String, onDismiss: () -> Unit) {
    val pal = LocalPalette.current
    val inf = rememberInfiniteTransition(label = "alert")
    val pulse by inf.animateFloat(0f, 1f, infiniteRepeatable(tween(2200), RepeatMode.Restart), label = "pulse")
    val scrim = if (pal.isLight) Color(0xFAF1F3F2) else Color(0xFA0D0F10)
    Box(
        Modifier.fillMaxSize().background(scrim).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(900.dp)) {
            for (k in 0..1) {
                val p = (pulse + k * 0.5f) % 1f
                drawCircle(pal.warn.copy(alpha = 0.22f * (1f - p)), size.minDimension / 2 * (0.35f + 0.65f * p), Offset(size.width / 2, size.height / 2), style = Stroke(3.dp.toPx()))
            }
        }
        Column(Modifier.padding(horizontal = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            BellGlyph(pal.warn, 96.dp)
            Spacer(Modifier.height(20.dp))
            Text(title.uppercase(), fontSize = 20.sp, letterSpacing = 4.sp, color = pal.warn, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(12.dp))
            Text(text, fontSize = 52.sp, fontWeight = FontWeight.Medium, color = pal.text, textAlign = TextAlign.Center, lineHeight = 64.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(40.dp))
            Box(
                Modifier.height(72.dp).width(260.dp).clip(RoundedCornerShape(36.dp)).background(pal.warn).clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) { Text("Dismiss", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = if (pal.isLight) Color.White else Color(0xFF14100A)) }
        }
    }
}

/** Small "Guest" indicator of the status row. */
@Composable
private fun GuestChip() {
    val pal = LocalPalette.current
    Row(
        Modifier.clip(RoundedCornerShape(14.dp)).background(pal.warn.copy(alpha = 0.18f)).padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(Modifier.size(16.dp)) {
            val s = size.minDimension
            drawCircle(pal.warn, s * 0.2f, Offset(s / 2, s * 0.3f))
            drawArc(pal.warn, 180f, 180f, true, Offset(s * 0.12f, s * 0.55f), androidx.compose.ui.geometry.Size(s * 0.76f, s * 0.8f))
        }
        Spacer(Modifier.width(8.dp))
        Text("Guest", fontSize = 15.sp, color = pal.warn, fontWeight = FontWeight.SemiBold)
    }
}
