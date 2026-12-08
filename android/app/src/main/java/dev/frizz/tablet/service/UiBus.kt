package dev.frizz.tablet.service

import dev.frizz.tablet.net.Panel

/** What the composables may ask of the app. Implemented by [ScreenManager]; the UI never touches the hub directly. */
interface UiHandler {
    /** Send [text] to Frizz as if the user said it (starts a session if none is running). */
    fun say(text: String)
    /** The close button of a full-screen thing: closes exactly that screen. */
    fun dismissScreen()
    /** Back gesture: same order as the close_screen tool (sheet, then screen, then the answer). */
    fun back()
    /** Close button of the answer elements on the normal screen / of the sheet over a screen. */
    fun closeAnswer()
    fun closeSheet()
    /** Expand the answer elements to the full-screen panel view. */
    fun expandAnswer()
    /** Somebody touched the elements: restart their idle timeout. */
    fun touchAnswer()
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
