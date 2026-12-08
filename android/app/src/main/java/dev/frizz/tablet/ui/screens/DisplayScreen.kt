package dev.frizz.tablet.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.frizz.tablet.display.DisplayHost
import dev.frizz.tablet.display.DisplayView
import dev.frizz.tablet.service.Screen
import dev.frizz.tablet.service.UiHandler
import dev.frizz.tablet.service.UiState
import dev.frizz.tablet.ui.LocalPalette
import kotlinx.coroutines.delay

/**
 * Whatever Frizz drew with `display`: a complete HTML document in a locked-down WebView (JavaScript off, no bridge, no network).
 * The title bar with the close button is the shared [ScreenChrome], OUTSIDE the WebView, so the page cannot cover or imitate it.
 * A new display card replaces the content in place (same composable, the WebView just loads the new document); a theme change reloads it.
 */
@Composable
fun DisplayScreen(d: Screen.Display, ui: UiState, light: Boolean, handler: UiHandler?) {
    val ctx = LocalContext.current
    val pal = LocalPalette.current
    var restart by remember { mutableIntStateOf(0) }
    var unresponsive by remember(restart) { mutableStateOf(false) }
    var gone by remember(restart) { mutableStateOf<Boolean?>(null) }
    val view = remember(restart) {
        DisplayView(ctx, object : DisplayHost {
            override fun onUnresponsive() { unresponsive = true }
            override fun onRendererGone(crashed: Boolean) { gone = crashed }
        })
    }
    DisposableEffect(view) { onDispose { view.destroy() } }
    val theme = if (light) "light" else "dark"
    LaunchedEffect(view, d.html, theme) { view.load(d.html, theme) }
    LaunchedEffect(unresponsive) { if (unresponsive) { delay(6000); if (unresponsive) view.terminateRenderer() } }

    ScreenChrome(title = d.title, ui = ui, onClose = { handler?.closeScreen() }) {
        Column(Modifier.fillMaxSize()) {
            if (unresponsive && gone == null) Row(
                Modifier.fillMaxWidth().background(pal.warn.copy(alpha = 0.18f)).padding(horizontal = 24.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("This page stopped responding. Frizz is still running.", fontSize = 17.sp, color = pal.text, modifier = Modifier.weight(1f))
                ChromeButton("Close it", { handler?.closeScreen() }, emphasised = true)
            }
            Box(Modifier.fillMaxSize().weight(1f)) {
                if (gone == null) AndroidView(factory = { view.webView }, modifier = Modifier.fillMaxSize())
                else Column(Modifier.fillMaxSize().padding(48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Text("The page crashed", fontSize = 30.sp, fontWeight = FontWeight.SemiBold, color = pal.text, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(8.dp))
                    Text("Frizz is fine. Ask me to show it again.", fontSize = 18.sp, color = pal.textDim, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(24.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        ChromeButton("Try again", { restart++ }, emphasised = true); ChromeButton("Close", { handler?.closeScreen() })
                    }
                }
            }
        }
    }
}
