package dev.frizz.tablet.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import dev.frizz.tablet.data.Settings
import dev.frizz.tablet.service.Screen
import dev.frizz.tablet.service.UiBus
import dev.frizz.tablet.service.UiState
import dev.frizz.tablet.ui.screens.DisplayScreen
import dev.frizz.tablet.ui.screens.PanelScreen
import dev.frizz.tablet.ui.screens.ReaderScreen
import dev.frizz.tablet.ui.screens.VideoScreen
import dev.frizz.tablet.ui.screens.WebScreen

/** Identity of a screen for transitions: same key = same content updated in place (no cross-fade, no WebView reload). */
private fun key(s: Screen?): String = when (s) {
    is Screen.Video -> "v:${s.videoId}:${s.nonce}"
    is Screen.Article -> "a:${s.url}:${s.title}"
    is Screen.Web -> "w:${s.url}"
    is Screen.PanelView -> "p:${s.panel.id}"
    is Screen.Display -> "display"
    null -> "none"
}

/** Full-screen content on top of the home screen. The chrome (close button, conversation pill) is part of each screen. */
@Composable
fun ScreenLayer(ui: UiState, settings: Settings, onTextSp: (Int) -> Unit) {
    val handler = UiBus.handler
    val light = LocalPalette.current.isLight
    AnimatedContent(
        targetState = ui.screen, contentKey = ::key, label = "screen",
        transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(200)) },
    ) { s ->
        when (s) {
            is Screen.Video -> VideoScreen(s, ui, handler)
            is Screen.Article -> ReaderScreen(s, ui, settings.readerTextSp, onTextSp, handler)
            is Screen.Web -> WebScreen(s, ui, handler)
            is Screen.PanelView -> PanelScreen(s, ui, handler)
            is Screen.Display -> DisplayScreen(s, ui, light, handler)
            null -> {}
        }
    }
}
