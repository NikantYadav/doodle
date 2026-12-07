package dev.frizz.tablet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.wake.AttemptTracker
import dev.frizz.tablet.wake.AudioWakeListener
import dev.frizz.tablet.wake.ListenerEvents
import dev.frizz.tablet.wake.OpenResult
import dev.frizz.tablet.wake.WakeEventLog
import dev.frizz.tablet.wake.WakeMeter
import dev.frizz.tablet.wake.WakeModels
import dev.frizz.tablet.wake.WakePrefs
import dev.frizz.tablet.wake.WakeRuntime
import dev.frizz.tablet.wake.WakeSelfTest
import dev.frizz.tablet.wake.WakeSensitivity
import dev.frizz.tablet.wake.WakeSource
import dev.frizz.tablet.wake.WakeSpec
import dev.frizz.tablet.wake.WakeState
import dev.frizz.tablet.wake.WakeTuning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One 20 Hz reading of [WakeMeter] plus the 2 s peak hold of the wake probability. */
private data class Snap(
    val rmsDb: Float = -90f, val peakDb: Float = -90f, val avg: Float = 0f, val hold: Float = 0f, val raw: Float = 0f,
    val fps: Float = 0f, val slices: Float = 0f, val audio: Float = 0f, val procAvg: Float = 0f, val procMax: Float = 0f,
    val detections: Int = 0, val gain: Float = 0f, val zero: Long = 0, val frames: Long = 0, val silenced: Boolean = false,
    val cutoff: Float = 0f, val source: String = "", val abi: String = "", val active: Boolean = false,
)

/**
 * Wake word diagnostics, opened from Settings > Wake word. While it is open the normal wake listener is PAUSED (mic
 * released) and this screen runs its own probe through the very same engine; closing it resumes the normal listener.
 */
@Composable
fun WakeDiagnosticsScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val pal = LocalPalette.current
    val store = remember { SettingsStore.get(ctx) }
    val prefs = remember { WakePrefs(ctx) }
    val settings by store.flow.collectAsState()
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf(prefs.source) }
    var gain by remember { mutableIntStateOf(prefs.gainDb) }
    var probeError by remember { mutableStateOf<String?>(null) }
    var probeUp by remember { mutableStateOf(false) }
    var snap by remember { mutableStateOf(Snap()) }
    var logVersion by remember { mutableIntStateOf(0) }
    var report by remember { mutableStateOf<WakeSelfTest.Report?>(null) }
    var selfRunning by remember { mutableStateOf(false) }

    // 10-attempt test
    var testing by remember { mutableStateOf(false) }
    var peaks by remember { mutableStateOf(listOf<Float>()) }
    var suggestion by remember { mutableStateOf<WakeTuning.Suggestion?>(null) }
    var applied by remember { mutableStateOf(false) }

    val modelId = remember(settings.wakeWord) { if (settings.wakeWord == WakeModels.OFF) WakeModels.DEFAULT else settings.wakeWord }
    val loaded = remember(modelId) { try { WakeModels.load(ctx, modelId) } catch (_: Exception) { null } }
    val shift = WakeSensitivity.shiftFor(modelId)
    val cutoff = loaded?.let { WakeSensitivity.effectiveCutoff(it.manifest.probabilityCutoff, settings.wakeSensitivity, shift) } ?: 0.87

    // Pause the normal listener, run the probe, always give the microphone back.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            WakeRuntime.log.add("diagnostics screen opened")
            WakeRuntime.engine?.setPaused(true)
            try {
                snapshotFlow { Triple(source, gain, settings.wakeSensitivity) }.collectLatest {
                    val m = loaded ?: run { probeError = "No wake model loaded"; return@collectLatest }
                    val c = WakeSensitivity.effectiveCutoff(m.manifest.probabilityCutoff, settings.wakeSensitivity, shift)
                    val spec = WakeSpec(m, WakeSensitivity.cutoffU8(c), source, gain, endOnWake = false)
                    val r = AudioWakeListener.open(ctx.applicationContext, spec, object : ListenerEvents {
                        override fun onEnded(reason: dev.frizz.tablet.wake.EndReason, detail: String) { probeError = "probe ended: $reason $detail"; probeUp = false }
                    }, { System.nanoTime() / 1_000_000 }, WakeRuntime.log)
                    when (r) {
                        is OpenResult.Ok -> { probeError = null; probeUp = true
                            try { awaitCancellation() } finally { withContext(NonCancellable) { r.listener.stop(); probeUp = false } } }
                        is OpenResult.Fail -> { probeError = r.message; probeUp = false; awaitCancellation() }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    WakeRuntime.engine?.setPaused(false)
                    WakeRuntime.log.add("diagnostics screen closed")
                }
            }
        }
    }

    // Poll the meter ~20x/s: peak hold, attempt tracking, log refresh.
    LaunchedEffect(Unit) {
        var hold = 0f; var holdAt = 0L
        val tracker = AttemptTracker { peak, _ ->
            if (testing && peaks.size < 10) {
                peaks = peaks + peak
                if (peaks.size == 10) { testing = false; suggestion = WakeTuning.suggest(peaks, loaded?.manifest?.probabilityCutoff ?: 0.97, cutoff, shift) }
            }
        }
        var lastLog = -1
        while (true) {
            val now = System.nanoTime() / 1_000_000
            val avg = WakeMeter.avgU8 / 255f
            if (avg >= hold || now - holdAt > 2000) { hold = avg; holdAt = now }
            if (WakeMeter.active) tracker.onSample(now, WakeMeter.rmsDb, WakeMeter.avgU8)
            snap = Snap(WakeMeter.rmsDb, WakeMeter.peakDb, avg, hold, WakeMeter.probU8 / 255f, WakeMeter.framesPerSec, WakeMeter.slicesPerSec,
                WakeMeter.audioSecPerSec, WakeMeter.procMsAvg, WakeMeter.procMsMax, WakeMeter.detections, WakeMeter.gainDb, WakeMeter.zeroFrames,
                WakeMeter.frames, WakeMeter.silenced, WakeMeter.cutoffU8 / 255f, WakeMeter.source, WakeMeter.abi, WakeMeter.active)
            if (WakeRuntime.log.version != lastLog) { lastLog = WakeRuntime.log.version; logVersion = lastLog }
            delay(50)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(pal.bg)) {
        val wide = maxWidth > 900.dp
        val left: @Composable () -> Unit = {
            LiveCard(snap, cutoff.toFloat(), probeUp, probeError, source.id)
            ThroughputCard(snap, probeUp)
            TestCard(testing, peaks, suggestion, applied, cutoff, onStart = {
                peaks = emptyList(); suggestion = null; applied = false; testing = true
            }, onStop = {
                testing = false
                if (peaks.isNotEmpty()) suggestion = WakeTuning.suggest(peaks, loaded?.manifest?.probabilityCutoff ?: 0.97, cutoff, shift)
            }, onApply = {
                suggestion?.let { s -> store.save(store.current.copy(wakeSensitivity = s.sensitivity)); applied = true
                    WakeRuntime.log.add("sensitivity set to ${"%.2f".format(s.sensitivity)} (threshold ${"%.2f".format(s.cutoff)}) from the 10-attempt test") }
            })
        }
        val right: @Composable () -> Unit = {
            SourceCard(source, gain, WakeSource.available(ctx), snap,
                onSource = { source = it; prefs.source = it; WakeRuntime.log.add("audio source set to ${it.id}") },
                onGain = { gain = it; prefs.gainDb = it; WakeRuntime.log.add("gain set to ${WakePrefs.gainLabel(it)}") })
            SelfTestCard(report, selfRunning) {
                selfRunning = true
                scope.launch(Dispatchers.Default) {
                    val r = try { WakeSelfTest.runAll(ctx.applicationContext, modelId.takeIf { it != WakeModels.CUSTOM } ?: WakeModels.DEFAULT) }
                    catch (t: Throwable) { null }
                    report = r; selfRunning = false
                    WakeRuntime.log.add("self-test: " + (r?.verdict ?: "crashed"))
                }
            }
            LogCard(logVersion)
        }
        Column(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Wake word diagnostics", fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                    Text("The normal wake listener is paused while this screen is open and resumes when you leave.", fontSize = 14.sp, color = pal.textDim)
                }
                Button(onClick = onClose, modifier = Modifier.height(52.dp)) { Text("Close", fontSize = 17.sp) }
            }
            Spacer(Modifier.height(14.dp))
            if (wide) Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) { left() }
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) { right() }
            } else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) { left(); right() }
        }
    }
}

@Composable
private fun Card(title: String, content: @Composable () -> Unit) {
    val pal = LocalPalette.current
    Glass(Modifier.fillMaxWidth(), corner = 24.dp) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title.uppercase(), fontSize = 13.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold, color = pal.accent)
            content()
        }
    }
}

/** Horizontal bar 0..1 with optional marker lines (fractions) and a hold marker. */
@Composable
private fun Bar(value: Float, color: Color, markers: List<Pair<Float, Color>> = emptyList(), hold: Float? = null) {
    val pal = LocalPalette.current
    Box(Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(11.dp)).background(pal.glassBorder.copy(alpha = if (pal.isLight) 0.5f else 0.14f))) {
        Box(Modifier.fillMaxWidth(value.coerceIn(0f, 1f)).fillMaxHeight().background(color))
        hold?.let { h -> Row(Modifier.fillMaxSize()) {
            Spacer(Modifier.weight(h.coerceIn(0.001f, 0.999f))); Box(Modifier.width(4.dp).fillMaxHeight().background(pal.text)); Spacer(Modifier.weight((1f - h).coerceIn(0.001f, 0.999f))) } }
        markers.forEach { (m, c) -> Row(Modifier.fillMaxSize()) {
            Spacer(Modifier.weight(m.coerceIn(0.001f, 0.999f))); Box(Modifier.width(3.dp).fillMaxHeight().background(c)); Spacer(Modifier.weight((1f - m).coerceIn(0.001f, 0.999f))) } }
    }
}

private fun dbFrac(db: Float) = ((db + 80f) / 80f).coerceIn(0f, 1f)

@Composable
private fun LiveCard(s: Snap, cutoff: Float, up: Boolean, err: String?, src: String) {
    val pal = LocalPalette.current
    Card("Live") {
        if (err != null) Text("Microphone probe: $err", color = pal.danger, fontSize = 15.sp)
        else if (!up) Text("Opening the microphone…", color = pal.textDim, fontSize = 15.sp)
        val health = WakeRuntime.engine?.health?.collectAsState()?.value
        Text("Normal listener: ${health?.state ?: "not running"}${health?.restarts?.takeIf { it > 0 }?.let { "  (restarted $it times since app start)" } ?: ""}" +
            (if (health?.state == WakeState.PAUSED) "  - paused for this screen" else ""), fontSize = 14.sp, color = pal.textDim)
        Text("Mic level   ${"%.0f".format(s.rmsDb)} dBFS rms, peak ${"%.0f".format(s.peakDb)} dBFS   (source $src, gain ${"%.0f".format(s.gain)} dB)", fontSize = 15.sp)
        Bar(dbFrac(s.rmsDb), if (s.rmsDb < -60) pal.warn else pal.ok, markers = listOf(dbFrac(-60f) to pal.textFaint))
        Text(when {
            s.silenced -> "Android is SILENCING this capture (another app or a background restriction)."
            up && s.frames > 40 && s.zero >= s.frames - 2 -> "All-zero audio: the microphone delivers digital silence."
            s.rmsDb < -75 && up -> "Very quiet input. Speak near the tablet, or raise the gain."
            else -> "Speech at normal distance should reach roughly -45 to -25 dBFS. Left of the line (-60) is hard for the model."
        }, fontSize = 13.sp, color = pal.textDim)
        Spacer(Modifier.height(4.dp))
        Text("Wake probability   now ${"%.0f".format(s.avg * 100)} %   hold (2 s) ${"%.0f".format(s.hold * 100)} %   threshold ${"%.0f".format(cutoff * 100)} %", fontSize = 15.sp)
        Bar(s.avg, if (s.avg > cutoff) pal.ok else pal.accent, markers = listOf(cutoff to pal.danger), hold = s.hold)
        Text("It wakes when the bar's value stays above the red line. \"Would wake\" count since the screen opened: ${s.detections}", fontSize = 13.sp, color = pal.textDim)
    }
}

@Composable
private fun ThroughputCard(s: Snap, up: Boolean) {
    val pal = LocalPalette.current
    val verdict = when {
        !up || s.fps == 0f -> "measuring…" to pal.textDim
        s.audio < 0.95f -> "AUDIO IS BEING DROPPED: only ${"%.2f".format(s.audio)} s of audio per second reaches the engine (CPU too slow or the mic stalls)." to pal.danger
        s.procAvg > 20f -> "Engine uses more than half of each 40 ms frame (${"%.1f".format(s.procAvg)} ms): CPU is close to falling behind." to pal.warn
        else -> "OK: real time with headroom." to pal.ok
    }
    Card("Throughput (expected: 25 frames/s, 100 feature slices/s, 1.00 audio-s per s)") {
        Text("Frames/s ${"%.1f".format(s.fps)}   slices/s ${"%.0f".format(s.slices)}   audio per second ${"%.2f".format(s.audio)}   engine time per 40 ms frame: avg ${"%.1f".format(s.procAvg)} ms, max ${"%.1f".format(s.procMax)} ms", fontSize = 15.sp)
        Text(verdict.first, color = verdict.second, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        if (s.abi.isNotEmpty()) Text("Native library loaded: ${s.abi}", fontSize = 13.sp, color = pal.textDim)
    }
}

@Composable
private fun TestCard(testing: Boolean, peaks: List<Float>, sug: WakeTuning.Suggestion?, applied: Boolean, cutoff: Double,
                     onStart: () -> Unit, onStop: () -> Unit, onApply: () -> Unit) {
    val pal = LocalPalette.current
    Card("Say it 10 times") {
        Text(if (testing) "Say \"Hey Jarvis\" now, then pause about two seconds. Attempt ${minOf(peaks.size + 1, 10)} of 10."
            else "Say your wake phrase ten times, as you normally would from where the tablet stands, one second apart or more.", fontSize = 15.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!testing) FilledTonalButton(onClick = onStart, modifier = Modifier.height(50.dp)) { Text(if (peaks.isEmpty()) "Start" else "Restart", fontSize = 16.sp) }
            else OutlinedButton(onClick = onStop, modifier = Modifier.height(50.dp)) { Text("Stop and evaluate", fontSize = 16.sp) }
        }
        peaks.forEachIndexed { i, p ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}", Modifier.width(26.dp), fontSize = 14.sp)
                Box(Modifier.weight(1f)) { Bar(p, if (p > cutoff) pal.ok else pal.warn, markers = listOf(cutoff.toFloat() to pal.danger)) }
                Text("  ${"%.0f".format(p * 100)} %  ${if (p > cutoff) "wakes" else "missed"}", Modifier.width(110.dp), fontSize = 14.sp, color = if (p > cutoff) pal.ok else pal.warn)
            }
        }
        sug?.let {
            Text("Result: ${peaks.count { p -> p > cutoff }} of ${it.attempts} would wake at the current threshold (${"%.0f".format(cutoff * 100)} %).", fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(it.note, fontSize = 14.sp, color = pal.textDim)
            if (it.changes) {
                Text("Suggested sensitivity ${"%.2f".format(it.sensitivity)} (threshold ${"%.0f".format(it.cutoff * 100)} %): ${it.hitsSuggested} of ${it.attempts} would wake.", fontSize = 15.sp)
                Button(onClick = onApply, enabled = !applied, modifier = Modifier.height(50.dp)) { Text(if (applied) "Applied" else "Apply", fontSize = 16.sp) }
            }
        }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val pal = LocalPalette.current
    Box(Modifier.clip(RoundedCornerShape(14.dp)).background(if (selected) pal.accent else pal.glassBorder.copy(alpha = if (pal.isLight) 0.5f else 0.14f))
        .clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(label, fontSize = 15.sp, color = if (selected) (if (pal.isLight) Color.White else Color(0xFF10142B)) else pal.text)
    }
}

@Composable
private fun SourceCard(source: WakeSource, gain: Int, sources: List<WakeSource>, s: Snap, onSource: (WakeSource) -> Unit, onGain: (Int) -> Unit) {
    val pal = LocalPalette.current
    Card("Audio source and gain (saved)") {
        sources.forEach { src ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onSource(src) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(22.dp).height(22.dp).clip(RoundedCornerShape(11.dp)).background(if (src == source) pal.accent else pal.glassBorder.copy(alpha = 0.4f)))
                Spacer(Modifier.width(12.dp)); Text(src.label, fontSize = 16.sp)
            }
        }
        Text("Try a different source if the mic level above stays very low or the wake word never reacts. Voice communication adds echo cancellation (useful while music plays, unverified on this tablet).", fontSize = 13.sp, color = pal.textDim)
        Text("Software gain before the detector: ${WakePrefs.gainLabel(gain)}${if (gain == WakePrefs.AUTO) "  (now ${"%.0f".format(s.gain)} dB)" else ""}", fontSize = 15.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            listOf(WakePrefs.AUTO, 0, 6, 12, 18, 24, 30).forEach { g -> Chip(if (g == WakePrefs.AUTO) "Auto" else if (g == 0) "0" else "+$g", gain == g) { onGain(g) } }
        }
        Text("Auto raises quiet speech up to +24 dB and never clips loud speech (recommended). Fixed gain also clips loud speech.", fontSize = 13.sp, color = pal.textDim)
    }
}

@Composable
private fun SelfTestCard(report: WakeSelfTest.Report?, running: Boolean, onRun: () -> Unit) {
    val pal = LocalPalette.current
    Card("Self-test of the real engine on this device") {
        Text("Plays short bundled recordings through the same native frontend + TFLite model + detector the microphone uses, and compares the result with what the PC reference produced for the same clips.", fontSize = 14.sp, color = pal.textDim)
        FilledTonalButton(onClick = onRun, enabled = !running, modifier = Modifier.height(50.dp)) { Text(if (running) "Running…" else "Run self-test", fontSize = 16.sp) }
        report?.let { r ->
            Text("ABI: ${r.abi}", fontSize = 14.sp)
            Text("Speed: ${"%.0f".format(r.speedX)}x real time", fontSize = 14.sp)
            Text(r.verdict, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = if (r.allOk) pal.ok else pal.danger)
            Text("clip: expected (max prob / peak avg / wakes) vs actual", fontSize = 12.sp, color = pal.textFaint)
            r.rows.forEach { row ->
                val e = row.exp; val a = row.actual
                Text((if (row.ok) "OK   " else "FAIL ") + e.label + "\n      expected ${e.maxProb} / ${e.peakAvg} / ${e.detections}   actual " +
                    (a?.let { "${it.maxProbability} / ${it.peakAverage} / ${it.detectionsMs.size}" } ?: (row.error ?: "?")) + (if (row.note.isNotEmpty() && !row.ok) "\n      ${row.note}" else ""),
                    fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = if (row.ok) pal.text else pal.danger)
            }
        }
    }
}

@Composable
private fun LogCard(version: Int) {
    val pal = LocalPalette.current
    val lines = remember(version) { WakeRuntime.log.snapshot().takeLast(80).reversed() }
    Card("Wake listener event log (newest first, kept across restarts)") {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { WakeRuntime.log.clear() }) { Text("Clear") }
        }
        if (lines.isEmpty()) Text("(empty)", color = pal.textFaint, fontSize = 12.sp)
        lines.forEach { Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = if (it.contains("DIED") || it.contains("WATCHDOG") || it.contains("SILENCED") || it.contains("FAILED")) pal.warn else pal.textDim) }
    }
}
