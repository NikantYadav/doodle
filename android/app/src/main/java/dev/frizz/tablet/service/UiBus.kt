package dev.frizz.tablet.service

import dev.frizz.tablet.net.Panel

/** What the composables may ask of the app. Implemented by [ScreenManager]; the UI never touches the hub directly. */
interface UiHandler {
    /** Send [text] to Frizz as if the user said it (starts a session if none is running). */
    fun say(text: String)
    fun closeScreen()
    fun openPanel(panel: Panel)
    fun openUrl(url: String, title: String)
    fun checkItem(panelId: String, section: Int, item: Int, done: Boolean)
    fun videoState(playing: Boolean)
    fun videoError(code: Int)
    fun toggleVideoFullscreen()
}

/** Process-wide hook between the composables and the controller (same pattern as [AssistantState]). */
object UiBus {
    @Volatile var handler: UiHandler? = null
}
