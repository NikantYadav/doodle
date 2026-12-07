package dev.frizz.tablet.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.collectAsState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.net.HubClient
import dev.frizz.tablet.wake.WakeManifest
import dev.frizz.tablet.wake.WakeModelException
import dev.frizz.tablet.wake.WakeModels
import dev.frizz.tablet.wake.WakeSensitivity
import kotlinx.coroutines.launch


private enum class Sec(val title: String, val blurb: String) {
    Connection("Connection", "Your Frizz hub"),
    Wake("Wake word", "Offline detection"),
    Display("Display & Night mode", "Theme, clock, quiet hours"),
    Audio("Audio", "Microphone and conversation"),
    Permissions("Permissions", "What Android needs to allow"),
    About("About", "Version and licences"),
}

private fun fmtHour(h: Int, use24: Boolean) =
    if (use24) "%02d:00".format(h) else "${if (h % 12 == 0) 12 else h % 12}:00 ${if (h < 12) "AM" else "PM"}"

@Composable
fun SettingsScreen(store: SettingsStore, onRequestMic: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val pal = LocalPalette.current
    val scope = rememberCoroutineScope()
    val live by store.flow.collectAsState()
    val initial = store.current
    var hubUrl by remember { mutableStateOf(initial.hubUrl) }
    var deviceKey by remember { mutableStateOf(initial.deviceKey) }
    var wakeWord by remember { mutableStateOf(initial.wakeWord) }
    var sensitivity by remember { mutableStateOf(initial.wakeSensitivity) }
    var muteWhileSpeaking by remember { mutableStateOf(initial.muteWhileSpeaking) }
    var nightDim by remember { mutableStateOf(initial.nightDim) }
    var nightStart by remember { mutableIntStateOf(initial.nightStartHour) }
    var nightEnd by remember { mutableIntStateOf(initial.nightEndHour) }
    var use24h by remember { mutableStateOf(initial.use24h) }
    var idle by remember { mutableStateOf(initial.idleTimeoutSec.toFloat()) }
    var testResult by remember { mutableStateOf("") }
    var customInfo by remember { mutableStateOf(WakeModels.customInfo(ctx)) }
    var customMsg by remember {
        mutableStateOf(customInfo?.let { "Custom model: ${it.label}" } ?: "No custom model imported yet (pick a .tflite and its .json together)")
    }
    val bundled = remember { WakeModels.bundled(ctx) }
    var kwMenu by remember { mutableStateOf(false) }
    var showWakeDiag by remember { mutableStateOf(false) }
    var section by remember { mutableStateOf(Sec.Connection) }

    // Re-read permission state whenever we come back from a system settings screen.
    var tick by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycle.addObserver(o); onDispose { lifecycle.removeObserver(o) }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            customMsg = try {
                val files = uris.map { u -> u to ctx.contentResolver.openInputStream(u)!!.use { it.readBytes() } }
                val tflite = files.firstOrNull { WakeManifest.looksLikeTflite(it.second) }?.second
                    ?: throw WakeModelException("No .tflite model among the selected files")
                val json = files.firstOrNull { (_, b) -> b.size < 64 * 1024 && b.toString(Charsets.UTF_8).trimStart().startsWith("{") }
                    ?.second?.toString(Charsets.UTF_8)
                    ?: throw WakeModelException("No .json manifest among the selected files (select both files at once)")
                val m = WakeModels.importCustom(ctx, tflite, json)
                customInfo = WakeModels.customInfo(ctx)
                wakeWord = WakeModels.CUSTOM
                "Imported \"${m.wakeWord}\" (cutoff ${"%.2f".format(m.probabilityCutoff)}, window ${m.slidingWindowSize})"
            } catch (e: WakeModelException) { "Import failed: ${e.message}" }
            catch (e: Exception) { "Import failed: ${e.message}" }
        }
    }

    // The theme is persisted the moment it is picked (applies instantly); everything else on Save.
    fun current() = store.current.copy(hubUrl = hubUrl, deviceKey = deviceKey, wakeWord = wakeWord, wakeSensitivity = sensitivity,
        muteWhileSpeaking = muteWhileSpeaking, nightDim = nightDim, idleTimeoutSec = idle.toInt(),
        nightStartHour = nightStart, nightEndHour = nightEnd, use24h = use24h)
    val canSave = hubUrl.isNotBlank() && deviceKey.isNotBlank()

    @Composable
    fun content(sec: Sec) {
        when (sec) {
            Sec.Connection -> {
                OutlinedTextField(hubUrl, { hubUrl = it }, label = { Text("Hub URL (https://your-hub.vercel.app)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(deviceKey, { deviceKey = it }, label = { Text("Device key (X-Frizz-Key)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(onClick = {
                        testResult = "Testing…"
                        scope.launch {
                            testResult = try {
                                HubClient({ hubUrl }, { deviceKey }).health().take(120).let { "Connected: $it" }
                            } catch (e: Exception) { "Failed: ${e.message}" }
                        }
                    }, modifier = Modifier.height(52.dp)) { Text("Test connection", fontSize = 16.sp) }
                    Spacer(Modifier.width(16.dp))
                    Text(testResult, fontSize = 15.sp, color = pal.textDim, modifier = Modifier.weight(1f))
                }
            }
            Sec.Wake -> {
                val selectedLabel = when (wakeWord) {
                    WakeModels.OFF -> "Off (tap to talk only)"
                    WakeModels.CUSTOM -> "Custom: " + (customInfo?.label ?: "not imported")
                    else -> bundled.firstOrNull { it.id == wakeWord }?.label ?: wakeWord
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        OutlinedButton(onClick = { kwMenu = true }, modifier = Modifier.height(52.dp)) { Text(selectedLabel, fontSize = 16.sp) }
                        DropdownMenu(kwMenu, { kwMenu = false }) {
                            bundled.forEach { m -> DropdownMenuItem(text = { Text(m.label) }, onClick = { wakeWord = m.id; kwMenu = false }) }
                            customInfo?.let { c -> DropdownMenuItem(text = { Text("Custom: ${c.label}") }, onClick = { wakeWord = WakeModels.CUSTOM; kwMenu = false }) }
                            DropdownMenuItem(text = { Text("Off (tap to talk only)") }, onClick = { wakeWord = WakeModels.OFF; kwMenu = false })
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.height(52.dp)) { Text("Import .tflite + .json", fontSize = 16.sp) }
                }
                Text(customMsg, fontSize = 14.sp, color = pal.textDim)
                if (wakeWord != WakeModels.OFF) {
                    val base = remember(wakeWord, customInfo) {
                        try { WakeModels.load(ctx, wakeWord).manifest.probabilityCutoff } catch (_: Exception) { null }
                    }
                    val shown = base?.let { "  (threshold ${"%.0f".format(WakeSensitivity.effectiveCutoff(it, sensitivity, WakeSensitivity.shiftFor(wakeWord)) * 100)} %)" } ?: ""
                    Text("Sensitivity: ${"%.2f".format(sensitivity)}$shown", fontSize = 17.sp)
                    Slider(sensitivity, { sensitivity = it }, valueRange = 0f..1f)
                    Text("Left: fewer false alarms. Right: reacts more easily. Middle = as trained.", fontSize = 13.sp, color = pal.textDim)
                }
                OutlinedButton(onClick = { showWakeDiag = true }, modifier = Modifier.height(52.dp)) { Text("Wake word diagnostics", fontSize = 16.sp) }
                Text("Offline microWakeWord models by ESPHome (Apache-2.0). No account or key needed.", fontSize = 13.sp, color = pal.textFaint)
            }
            Sec.Display -> {
                Text("Theme", fontSize = 17.sp, fontWeight = FontWeight.Medium)
                Segmented(
                    listOf("Dark" to Settings.THEME_DARK, "Light" to Settings.THEME_LIGHT, "System" to Settings.THEME_SYSTEM), live.theme,
                ) { store.save(store.current.copy(theme = it)) }
                ToggleRow("24-hour clock", use24h) { use24h = it }
                ToggleRow("Night mode (dim amber clock, very low brightness)", nightDim) { nightDim = it }
                if (nightDim) {
                    HourStepper("Starts at", nightStart, use24h) { nightStart = it }
                    HourStepper("Ends at", nightEnd, use24h) { nightEnd = it }
                    Text("Tap the screen at night to wake the normal display for a few seconds. Night mode overrides the theme.", fontSize = 13.sp, color = pal.textDim)
                }
            }
            Sec.Audio -> {
                ToggleRow("Mute mic while Frizz speaks (prevents echo)", muteWhileSpeaking) { muteWhileSpeaking = it }
                Text("End conversation after ${idle.toInt()} s of silence", fontSize = 17.sp)
                Slider(idle, { idle = it }, valueRange = 6f..30f)
            }
            Sec.Permissions -> {
                @Suppress("UNUSED_EXPRESSION") tick
                PermRow("Microphone", Perms.mic(ctx)) { onRequestMic() }
                PermRow("Ignore battery optimisation", Perms.batteryExempt(ctx)) { launch(ctx, Perms.batteryIntent(ctx)) }
                PermRow("Modify system settings (brightness)", Perms.writeSettings(ctx)) { launch(ctx, Perms.writeSettingsIntent(ctx)) }
                PermRow("Display over other apps (boot start, open_app)", Perms.overlay(ctx)) { launch(ctx, Perms.overlayIntent(ctx)) }
                if (android.os.Build.VERSION.SDK_INT >= 33) PermRow("Notifications", Perms.notifications(ctx)) { onRequestMic() }
            }
            Sec.About -> {
                Text("Frizz tablet ${dev.frizz.tablet.BuildConfig.VERSION_NAME}", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text("A voice assistant display for your Frizz hub, powered by Gemini Live.", fontSize = 15.sp, color = pal.textDim)
                Text("Hub: ${live.hubUrl.ifBlank { "not set" }}", fontSize = 15.sp, color = pal.textDim)
                Text("Wake word models: ESPHome microWakeWord (Apache-2.0).\nTypeface: Manrope by The Manrope Project Authors, SIL Open Font License 1.1 (assets/licenses/OFL-Manrope.txt).",
                    fontSize = 13.sp, color = pal.textFaint)
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(pal.bg)) {
        val landscape = maxWidth > maxHeight
        Box(Modifier.fillMaxSize().drawBehindAurora())
        if (landscape) {
            Row(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 32.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                Column(Modifier.width(300.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Settings", fontSize = 36.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 16.dp, bottom = 20.dp))
                    Sec.values().forEach { s ->
                        val sel = s == section
                        Box(
                            Modifier.fillMaxWidth().height(60.dp).clip(RoundedCornerShape(18.dp))
                                .background(if (sel) pal.accent.copy(alpha = 0.16f) else Color.Transparent)
                                .clickable { section = s }.padding(horizontal = 16.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) { Text(s.title, fontSize = 19.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal, color = if (sel) pal.accent else pal.text) }
                    }
                    Spacer(Modifier.weight(1f))
                    SaveBar(canSave, store.current.configured, { store.save(current()); onClose() }, onClose)
                }
                Glass(Modifier.weight(1f).fillMaxHeight(), corner = 32.dp) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(36.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        Text(section.title, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                        Text(section.blurb, fontSize = 16.sp, color = pal.textDim)
                        Spacer(Modifier.height(4.dp))
                        content(section)
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 28.dp)) {
                Text("Settings", fontSize = 36.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 8.dp, bottom = 16.dp))
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    Sec.values().forEach { s ->
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(s.title.uppercase(), fontSize = 14.sp, letterSpacing = 2.sp, fontWeight = FontWeight.SemiBold, color = pal.accent, modifier = Modifier.padding(start = 12.dp))
                            Glass(Modifier.fillMaxWidth(), corner = 28.dp) {
                                Column(Modifier.padding(28.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) { content(s) }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                SaveBar(canSave, store.current.configured, { store.save(current()); onClose() }, onClose)
            }
        }
        if (showWakeDiag) WakeDiagnosticsScreen(onClose = { showWakeDiag = false })
    }
}

@Composable
private fun Modifier.drawBehindAurora(): Modifier {
    val pal = LocalPalette.current
    val c = pal.aurora.getValue(AuroraMood.IDLE)
    return this.drawBehind {
        val r = maxOf(size.width, size.height) * 0.6f
        translate(size.width * 0.12f, size.height * 0.1f) {
            drawCircle(Brush.radialGradient(listOf(c[0].copy(alpha = pal.auroraAlpha * 0.8f), Color.Transparent), Offset.Zero, r), r, Offset.Zero)
        }
        translate(size.width * 0.95f, size.height * 0.95f) {
            drawCircle(Brush.radialGradient(listOf(c[2].copy(alpha = pal.auroraAlpha * 0.7f), Color.Transparent), Offset.Zero, r), r, Offset.Zero)
        }
    }
}

@Composable
private fun SaveBar(canSave: Boolean, hasCancel: Boolean, onSave: () -> Unit, onCancel: () -> Unit) {
    val pal = LocalPalette.current
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxWidth()) {
        Button(onClick = onSave, enabled = canSave, colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = pal.accent, contentColor = onAccent(pal)), modifier = Modifier.height(56.dp).weight(1f)) { Text("Save", fontSize = 18.sp) }
        if (hasCancel) OutlinedButton(onClick = onCancel, modifier = Modifier.height(56.dp).weight(1f)) { Text("Cancel", fontSize = 18.sp) }
    }
}

@Composable
private fun Segmented(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    val pal = LocalPalette.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(pal.glassBorder.copy(alpha = if (pal.isLight) 0.5f else 0.12f)).padding(4.dp)) {
        options.forEach { (label, v) ->
            val sel = v == selected
            Box(
                Modifier.weight(1f).height(52.dp).clip(RoundedCornerShape(14.dp))
                    .background(if (sel) pal.accent else Color.Transparent).clickable { onSelect(v) },
                contentAlignment = Alignment.Center,
            ) { Text(label, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = if (sel) onAccent(pal) else pal.text) }
        }
    }
}

@Composable
private fun HourStepper(label: String, hour: Int, use24: Boolean, onChange: (Int) -> Unit) {
    val pal = LocalPalette.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 17.sp, modifier = Modifier.weight(1f))
        StepBtn("−") { onChange((hour + 23) % 24) }
        Text(fmtHour(hour, use24), fontSize = 20.sp, fontWeight = FontWeight.Medium, color = pal.text, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.width(120.dp))
        StepBtn("+") { onChange((hour + 1) % 24) }
    }
}

@Composable
private fun StepBtn(t: String, onClick: () -> Unit) {
    val pal = LocalPalette.current
    Box(Modifier.size(52.dp).clip(CircleShape).background(pal.glassBorder.copy(alpha = if (pal.isLight) 0.5f else 0.14f)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Text(t, fontSize = 26.sp, color = pal.text)
    }
}

private fun launch(ctx: Context, i: Intent) {
    try { ctx.startActivity(i) } catch (_: Exception) {
        try { ctx.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }
}

@Composable
private fun ToggleRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 17.sp, modifier = Modifier.weight(1f).padding(end = 16.dp))
        Switch(value, onChange)
    }
}

@Composable
private fun PermRow(label: String, granted: Boolean, onGrant: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        val pal = LocalPalette.current
        Box(Modifier.size(10.dp).clip(CircleShape).background(if (granted) pal.ok else pal.warn))
        Spacer(Modifier.width(14.dp))
        Text(label, fontSize = 17.sp, modifier = Modifier.weight(1f))
        if (!granted) OutlinedButton(onClick = onGrant, modifier = Modifier.height(48.dp)) { Text("Grant") }
    }
}

private fun onAccent(p: FrizzPalette) = if (p.isLight) Color.White else Color(0xFF10142B)
