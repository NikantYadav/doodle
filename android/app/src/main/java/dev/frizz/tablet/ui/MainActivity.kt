package dev.frizz.tablet.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.service.AssistantService
import dev.frizz.tablet.service.AssistantState
import kotlinx.coroutines.delay
import dev.frizz.tablet.service.Phase
import java.util.Calendar

class MainActivity : ComponentActivity() {
    private var askedPerms = false
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        AssistantService.start(this, fromUi = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val store = SettingsStore.get(this)

        setContent {
            val settings by store.flow.collectAsStateWithLifecycle()
            FrizzTheme(settings.theme) {
                val ui by AssistantState.state.collectAsStateWithLifecycle()
                var showSettings by remember { mutableStateOf(!store.current.configured) }
                var hour by remember { mutableIntStateOf(Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) }
                var awake by remember { mutableStateOf(false) }

                LaunchedEffect(Unit) {
                    while (true) { hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY); delay(30_000) }
                }
                LaunchedEffect(awake) { if (awake) { delay(20_000); awake = false } }
                val inNight = settings.nightDim && settings.isNightHour(hour)
                val busy = ui.phase != Phase.IDLE || ui.alarmRinging || ui.reminder != null
                val minimal = inNight && !awake && !busy && !showSettings
                LaunchedEffect(minimal, inNight, ui.windowBrightness) {
                    val lp = window.attributes
                    lp.screenBrightness = when {
                        minimal -> 0.01f
                        inNight -> 0.12f
                        ui.windowBrightness != null -> ui.windowBrightness!!
                        else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    }
                    window.attributes = lp
                }

                if (showSettings) {
                    SettingsScreen(
                        store = store,
                        onRequestMic = { permLauncher.launch(requiredRuntimePerms()) },
                        onClose = {
                            showSettings = false
                            AssistantService.start(this, AssistantService.ACTION_RELOAD, fromUi = true)
                        },
                    )
                } else {
                    AmbientScreen(
                        state = ui,
                        settings = settings,
                        minimal = minimal,
                        nightAwake = inNight && awake && !busy,
                        onTap = {
                            if (inNight) awake = true
                            if (!Perms.mic(this)) permLauncher.launch(requiredRuntimePerms())
                            else if (!store.current.configured) showSettings = true
                            else AssistantService.start(this, AssistantService.ACTION_TAP, fromUi = true)
                        },
                        onOpenSettings = { showSettings = true },
                        onDismissAlarm = { AssistantService.start(this, AssistantService.ACTION_DISMISS_ALARM, fromUi = true) },
                        onNightWake = { awake = true },
                    )
                }
            }
        }
    }

    private fun requiredRuntimePerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.RECORD_AUDIO)

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (!Perms.mic(this)) {
            if (!askedPerms) { askedPerms = true; permLauncher.launch(requiredRuntimePerms()) }
        } else AssistantService.start(this, fromUi = true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
    }
}
