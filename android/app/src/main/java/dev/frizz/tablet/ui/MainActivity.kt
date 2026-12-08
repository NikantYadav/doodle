package dev.frizz.tablet.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import dev.frizz.tablet.net.Mood
import dev.frizz.tablet.service.AnswerLogic
import dev.frizz.tablet.service.AssistantService
import dev.frizz.tablet.service.AssistantState
import dev.frizz.tablet.service.UiBus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.frizz.tablet.service.Phase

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
        window.attributes = window.attributes.also { it.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        val store = SettingsStore.get(this)

        setContent {
            val settings by store.flow.collectAsStateWithLifecycle()
            val mood by remember { AssistantState.state.map { AnswerLogic.effectiveMood(it.answer, it.phase) }.distinctUntilChanged() }
                .collectAsStateWithLifecycle(Mood.NEUTRAL)
            FrizzTheme(settings.theme, settings.home.accent, mood) {
                val ui by AssistantState.state.collectAsStateWithLifecycle()
                var showSettings by remember { mutableStateOf(!store.current.configured) }
                // Always the normal screen at the SYSTEM brightness. Only an explicit set_brightness (voice) may change the window.
                LaunchedEffect(ui.windowBrightness) {
                    val lp = window.attributes
                    lp.screenBrightness = ui.windowBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    window.attributes = lp
                }

                androidx.activity.compose.BackHandler(enabled = (ui.screen != null || ui.answer != null) && !showSettings) {
                    val sc = ui.screen
                    val sheet = dev.frizz.tablet.service.AnswerLogic.sheetVisible(ui.answer, sc != null)
                    if (!sheet && sc is dev.frizz.tablet.service.Screen.Video && sc.fullscreen) UiBus.handler?.toggleVideoFullscreen() else UiBus.handler?.back()
                }
                if (showSettings) {
                    androidx.activity.compose.BackHandler(enabled = store.current.configured) { showSettings = false }
                    SettingsScreen(
                        store = store,
                        onRequestMic = { permLauncher.launch(requiredRuntimePerms()) },
                        onClose = {
                            showSettings = false
                            AssistantService.start(this, AssistantService.ACTION_RELOAD, fromUi = true)
                        },
                    )
                } else if (ui.screen != null) {
                    Box(Modifier.fillMaxSize()) {
                        ScreenLayer(ui, settings) { sp -> store.save(store.current.copy(readerTextSp = sp)) }
                        // The answer over an open video / article / page / panel view: a sheet until closed or the conversation ends.
                        val sheet = dev.frizz.tablet.service.AnswerLogic.sheetVisible(ui.answer, true)
                        val shown = remember { arrayOfNulls<dev.frizz.tablet.service.Answer>(1) }
                        if (sheet) shown[0] = ui.answer
                        androidx.compose.animation.AnimatedVisibility(
                            sheet, Modifier.align(Alignment.BottomCenter),
                            enter = androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(380)) { it } + androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(300)),
                            exit = androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(300)) { it } + androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(250)),
                        ) { (ui.answer?.takeIf { it.panel != null } ?: shown[0])?.let { AnswerSheet(it, UiBus.handler) } }
                    }
                } else {
                    AmbientScreen(
                        state = ui,
                        settings = settings,
                        onTap = {
                            if (!Perms.mic(this)) permLauncher.launch(requiredRuntimePerms())
                            else if (!store.current.configured) showSettings = true
                            else AssistantService.start(this, AssistantService.ACTION_TAP, fromUi = true)
                        },
                        onOpenSettings = { showSettings = true },
                        onDismissAlarm = { AssistantService.start(this, AssistantService.ACTION_DISMISS_ALARM, fromUi = true) },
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
