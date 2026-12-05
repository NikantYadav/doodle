package dev.frizz.tablet.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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

@Composable
fun SettingsScreen(store: SettingsStore, onRequestMic: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val initial = store.current
    var hubUrl by remember { mutableStateOf(initial.hubUrl) }
    var deviceKey by remember { mutableStateOf(initial.deviceKey) }
    var wakeWord by remember { mutableStateOf(initial.wakeWord) }
    var sensitivity by remember { mutableStateOf(initial.wakeSensitivity) }
    var muteWhileSpeaking by remember { mutableStateOf(initial.muteWhileSpeaking) }
    var nightDim by remember { mutableStateOf(initial.nightDim) }
    var idle by remember { mutableStateOf(initial.idleTimeoutSec.toFloat()) }
    var testResult by remember { mutableStateOf("") }
    var customInfo by remember { mutableStateOf(WakeModels.customInfo(ctx)) }
    var customMsg by remember {
        mutableStateOf(customInfo?.let { "Custom model: ${it.label}" } ?: "No custom model imported yet (pick a .tflite and its .json together)")
    }
    val bundled = remember { WakeModels.bundled(ctx) }
    var kwMenu by remember { mutableStateOf(false) }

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

    fun current() = initial.copy(hubUrl = hubUrl, deviceKey = deviceKey, wakeWord = wakeWord, wakeSensitivity = sensitivity,
        muteWhileSpeaking = muteWhileSpeaking, nightDim = nightDim, idleTimeoutSec = idle.toInt())

    Column(
        Modifier.fillMaxSize().background(FrizzColors.Bg).verticalScroll(rememberScrollState()).padding(horizontal = 64.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Frizz settings", fontSize = 32.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Hub", fontSize = 20.sp, color = FrizzColors.Cyan)
                OutlinedTextField(hubUrl, { hubUrl = it }, label = { Text("Hub URL (https://your-hub.vercel.app)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(deviceKey, { deviceKey = it }, label = { Text("Device key (X-Frizz-Key)") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = {
                        testResult = "Testing…"
                        scope.launch {
                            testResult = try {
                                HubClient({ hubUrl }, { deviceKey }).health().take(120).let { "OK: $it" }
                            } catch (e: Exception) { "Failed: ${e.message}" }
                        }
                    }) { Text("Test connection") }
                    Spacer(Modifier.width(12.dp))
                    Text(testResult, fontSize = 14.sp, color = FrizzColors.TextDim)
                }

                Text("Wake word", fontSize = 20.sp, color = FrizzColors.Cyan, modifier = Modifier.padding(top = 12.dp))
                val selectedLabel = when (wakeWord) {
                    WakeModels.OFF -> "Off (tap to talk only)"
                    WakeModels.CUSTOM -> "Custom: " + (customInfo?.label ?: "not imported")
                    else -> bundled.firstOrNull { it.id == wakeWord }?.label ?: wakeWord
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { kwMenu = true }) { Text("Wake word: $selectedLabel") }
                    DropdownMenu(kwMenu, { kwMenu = false }) {
                        bundled.forEach { m ->
                            DropdownMenuItem(text = { Text(m.label) }, onClick = { wakeWord = m.id; kwMenu = false })
                        }
                        customInfo?.let { c ->
                            DropdownMenuItem(text = { Text("Custom: ${c.label}") }, onClick = { wakeWord = WakeModels.CUSTOM; kwMenu = false })
                        }
                        DropdownMenuItem(text = { Text("Off (tap to talk only)") }, onClick = { wakeWord = WakeModels.OFF; kwMenu = false })
                    }
                    Spacer(Modifier.width(12.dp))
                    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Import .tflite + .json") }
                }
                Text(customMsg, fontSize = 13.sp, color = FrizzColors.TextDim)
                if (wakeWord != WakeModels.OFF) {
                    val base = remember(wakeWord, customInfo) {
                        try { WakeModels.load(ctx, wakeWord).manifest.probabilityCutoff } catch (_: Exception) { null }
                    }
                    val shown = base?.let { "  (threshold ${"%.0f".format(WakeSensitivity.effectiveCutoff(it, sensitivity) * 100)} %)" } ?: ""
                    Text("Sensitivity: ${"%.2f".format(sensitivity)}$shown", fontSize = 16.sp)
                    Slider(sensitivity, { sensitivity = it }, valueRange = 0f..1f)
                    Text("Left: fewer false alarms. Right: reacts more easily. Middle = as trained.", fontSize = 12.sp, color = FrizzColors.TextDim)
                }
                Text("Offline microWakeWord models by ESPHome (Apache-2.0). No account or key needed.", fontSize = 12.sp, color = FrizzColors.TextDim)
            }

            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Behaviour", fontSize = 20.sp, color = FrizzColors.Cyan)
                ToggleRow("Mute mic while Frizz speaks (prevents echo)", muteWhileSpeaking) { muteWhileSpeaking = it }
                ToggleRow("Dim screen at night (23:00-06:00)", nightDim) { nightDim = it }
                Text("End conversation after ${idle.toInt()} s of silence", fontSize = 16.sp)
                Slider(idle, { idle = it }, valueRange = 6f..30f)

                Text("Permissions", fontSize = 20.sp, color = FrizzColors.Cyan, modifier = Modifier.padding(top = 12.dp))
                @Suppress("UNUSED_EXPRESSION") tick
                PermRow("Microphone", Perms.mic(ctx)) { onRequestMic() }
                PermRow("Ignore battery optimisation", Perms.batteryExempt(ctx)) { launch(ctx, Perms.batteryIntent(ctx)) }
                PermRow("Modify system settings (brightness)", Perms.writeSettings(ctx)) { launch(ctx, Perms.writeSettingsIntent(ctx)) }
                PermRow("Display over other apps (boot start, open_app)", Perms.overlay(ctx)) { launch(ctx, Perms.overlayIntent(ctx)) }
                if (android.os.Build.VERSION.SDK_INT >= 33) PermRow("Notifications", Perms.notifications(ctx)) { onRequestMic() }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Button(onClick = { store.save(current()); onClose() }, enabled = hubUrl.isNotBlank() && deviceKey.isNotBlank()) { Text("Save") }
            if (store.current.configured) OutlinedButton(onClick = onClose) { Text("Cancel") }
        }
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
        Text(label, fontSize = 16.sp, modifier = Modifier.weight(1f))
        Switch(value, onChange)
    }
}

@Composable
private fun PermRow(label: String, granted: Boolean, onGrant: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text((if (granted) "✅  " else "⚠️  ") + label, fontSize = 16.sp, modifier = Modifier.weight(1f))
        if (!granted) OutlinedButton(onClick = onGrant) { Text("Grant") }
    }
}
