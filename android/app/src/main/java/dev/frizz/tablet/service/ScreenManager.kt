package dev.frizz.tablet.service

import android.os.SystemClock
import android.util.Log
import dev.frizz.tablet.data.HomeLogic
import dev.frizz.tablet.data.HomeResult
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.media.MediaAction
import dev.frizz.tablet.media.MediaCommand
import dev.frizz.tablet.media.VideoMicPolicy
import dev.frizz.tablet.media.VideoResumePolicy
import dev.frizz.tablet.net.HubClient
import dev.frizz.tablet.net.Mood
import dev.frizz.tablet.net.Panel
import dev.frizz.tablet.net.UiCard
import dev.frizz.tablet.tools.ScreenHost
import dev.frizz.tablet.tools.UrlPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

/** Commands for the on-screen video player (collected by the video composable). */
object MediaBus {
    val commands = MutableSharedFlow<MediaCommand>(extraBufferCapacity = 16)
}

/**
 * Owns everything that is shown full screen (video, article, web page, expanded panel), the answer elements of the normal screen and the pinned items of the
 * home screen. Runs on the service scope; the composables only read [AssistantState] and call [UiHandler].
 */
class ScreenManager(
    private val scope: CoroutineScope,
    private val hub: HubClient,
    private val settings: SettingsStore,
    /** Sends text to Frizz (starting a session if needed). */
    private val sayFn: (String) -> Unit,
) : ScreenHost, UiHandler {
    companion object {
        private const val TAG = "ScreenManager"
    }

    private val videoPolicy = VideoResumePolicy()
    private val videoMic = VideoMicPolicy()
    /** True once a video plays during this conversation: the mic must not reach Gemini and the conversation should end. */
    val videoHasTheRoom: Boolean get() = videoMic.latched
    private var conversing = false
    /** Exchange counter and "is the old screen stale" rule; the controller feeds it the Live messages. */
    val turns = TurnTracker()
    /** The text/list card a tool put up and the exchange it came from (reminders, timers and songs are not tracked). */
    private var toolCard: Pair<UiCard, Int>? = null
    private var pinnedJob: Job? = null

    private val screen get() = AssistantState.state.value.screen

    // ---- cards -----------------------------------------------------------------------------------------

    /** Returns true when the card became a full-screen thing (so the caller must not show it as a card). */
    fun handleCard(card: UiCard): Boolean {
        when (card.type) {
            "video" -> {
                val id = card.videoId ?: return false
                videoMic.onVideoOpened()
                setScreen(Screen.Video(id, card.title.orEmpty(), card.subtitle.orEmpty(), card.image, nonce = SystemClock.elapsedRealtime()))
                AssistantState.update { it.copy(videoPlaying = false) }
            }
            "article" -> {
                val text = card.text.orEmpty()
                if (text.isBlank() && card.url != null) openUrl(card.url, card.title.orEmpty())
                else setScreen(Screen.Article(card.title.orEmpty(), card.subtitle.orEmpty(), card.image, card.url, text))
            }
            "panel" -> { showAnswer(card.panel ?: return false); dropToolCard() }
            "mood" -> showMood(card.mood ?: Mood.NEUTRAL)
            "keep" -> updateAnswer { AnswerLogic.keep(it, card.mood, turns.turn) }
            else -> return false
        }
        return true
    }

    private fun setScreen(s: Screen?) {
        if (s !is Screen.Video) AssistantState.update { it.copy(videoPlaying = false) }
        AssistantState.update { it.copy(screen = s) }
    }

    // ---- ScreenHost (tools) ----------------------------------------------------------------------------

    override fun openUrl(url: String, title: String) { setScreen(Screen.Web(url, title)) }
    override fun hasVideo() = screen is Screen.Video
    override fun media(cmd: MediaCommand) {
        videoPolicy.onCommand(cmd.action)
        videoMic.onCommand(cmd.action)
        if (cmd.action == MediaAction.FULLSCREEN) { toggleVideoFullscreen(); return }
        if (cmd.action == MediaAction.STOP) {
            // stop = pause + back to the start; the screen stays so "play" can restart it
            MediaBus.commands.tryEmit(cmd)
            return
        }
        MediaBus.commands.tryEmit(cmd)
    }
    override fun closeScreen() { closeNext() }
    override fun setGuestMode(on: Boolean) { settings.save(settings.current.copy(guestMode = on)) }
    override fun setHome(args: kotlinx.serialization.json.JsonObject): HomeResult {
        val cur = settings.current
        val r = HomeLogic.apply(cur.home, cur.theme, args)
        if (r.ok) settings.save(cur.copy(home = r.look, theme = r.theme))
        return r
    }

    // ---- answer elements ---------------------------------------------------------------------------------

    private val now get() = System.currentTimeMillis()
    private fun updateAnswer(f: (Answer?) -> Answer?) = AssistantState.update { it.copy(answer = f(it.answer)) }
    private var expiryJob: Job? = null

    /** show_panel: native elements on the normal screen (a panel with the same id updates in place). */
    fun showAnswer(panel: Panel) {
        val t = now
        if (screen is Screen.PanelView) setScreen(null)          // a new answer never sits as a sheet over an older panel
        AssistantState.update { it.copy(answer = AnswerLogic.show(it.answer, panel, t, conversing, screenOpen = it.screen != null, turn = turns.turn)) }
        startExpiry()
    }

    /** `mood` card: only tint the screen. */
    fun showMood(mood: Mood) { updateAnswer { AnswerLogic.mood(it, mood, now, conversing, turns.turn) }; startExpiry() }

    /** A tool's own preview card (weather, search...), remembered so it leaves with its exchange. */
    fun noteToolCard(card: UiCard) { toolCard = card to turns.turn }

    private fun dropToolCard() {
        val c = toolCard?.first ?: return
        AssistantState.update { if (it.card === c) it.copy(card = null) else it }
        toolCard = null
    }

    /** The current request has been answered: elements and preview cards of earlier ones go. */
    fun settle() {
        updateAnswer { AnswerLogic.settle(it, turns.turn) }
        if ((toolCard?.second ?: turns.turn) < turns.turn) dropToolCard()
    }

    /** The elements were touched (scroll, tap): restarts their idle timeout. */
    override fun touchAnswer() {
        val a = AssistantState.state.value.answer ?: return
        if (now - a.touchedAt > 3000) updateAnswer { AnswerLogic.touch(it, now) }       // throttled: scrolling fires this constantly
    }

    /** close_screen / Back: the sheet first, then the open screen, then the answer. */
    private fun closeNext() {
        val st = AssistantState.state.value
        when (AnswerLogic.closeStep(st.answer, st.screen != null)) {
            CloseStep.SHEET -> updateAnswer { it?.copy(sheetOpen = false) }
            CloseStep.SCREEN -> setScreen(null)
            CloseStep.ANSWER -> updateAnswer { null }
            CloseStep.NONE -> {}
        }
    }
    override fun dismissScreen() { setScreen(null) }
    override fun back() { closeNext() }
    override fun closeAnswer() { updateAnswer { null } }
    override fun closeSheet() { updateAnswer { it?.copy(sheetOpen = false) } }

    /** Expand: the elements become the full-screen panel view (no sheet over itself). */
    override fun expandAnswer() {
        val p = AssistantState.state.value.answer?.panel ?: return
        updateAnswer { null }
        openPanel(p)
    }

    private fun startExpiry() {
        if (expiryJob?.isActive == true) return
        expiryJob = scope.launch {
            while (true) {
                delay(10_000)
                val t = now
                AssistantState.update { st -> st.answer?.takeIf { AnswerLogic.expired(it, t) }?.let { st.copy(answer = null) } ?: st }
                if (AssistantState.state.value.answer == null) { expiryJob = null; return@launch }
            }
        }
    }

    // ---- UiHandler ---------------------------------------------------------------------------------------

    override fun say(text: String) = sayFn(text)
    override fun openPanel(panel: Panel) {
        val cur = screen
        val now = if (cur is Screen.PanelView && cur.panel.id == panel.id) SystemClock.elapsedRealtime() else 0L
        setScreen(Screen.PanelView(panel, now))
    }

    override fun videoState(playing: Boolean) { videoMic.onPlayerState(playing); AssistantState.update { if (it.videoPlaying != playing) it.copy(videoPlaying = playing) else it } }
    override fun videoError(code: Int) { Log.w(TAG, "video error $code") }

    override fun toggleVideoFullscreen() {
        val s = screen as? Screen.Video ?: return
        AssistantState.update { it.copy(screen = s.copy(fullscreen = !s.fullscreen)) }
    }

    override fun checkItem(panelId: String, section: Int, item: Int, done: Boolean) {
        applyCheck(panelId, section, item, done)
        scope.launch {
            try { hub.checkItem(panelId, section, item, done) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Log.w(TAG, "check failed: ${e.message}")
                applyCheck(panelId, section, item, !done)        // revert the optimistic tick
                AssistantState.update { it.copy(status = "Couldn't save the tick (hub unreachable)") }
                delay(5000)
                AssistantState.update { if (it.status.startsWith("Couldn't save the tick")) it.copy(status = "") else it }
            }
        }
    }

    private fun applyCheck(panelId: String, section: Int, item: Int, done: Boolean) = AssistantState.update { st ->
        val sc = st.screen
        st.copy(
            screen = if (sc is Screen.PanelView && sc.panel.id == panelId) sc.copy(panel = sc.panel.withChecked(section, item, done)) else sc,
            pinnedPanels = st.pinnedPanels.map { if (it.id == panelId) it.withChecked(section, item, done) else it },
            answer = st.answer?.let { a -> if (a.panel?.id == panelId) a.copy(panel = a.panel.withChecked(section, item, done), touchedAt = now) else a },
        )
    }

    // ---- video vs conversation ---------------------------------------------------------------------------

    /** Pause the video while Frizz and the user talk. */
    fun onConversationStart() {
        conversing = true
        updateAnswer { AnswerLogic.conversationStarted(it) }
        videoMic.onConversationStart()
        val st = AssistantState.state.value
        if (videoPolicy.onConversationStart(st.screen is Screen.Video && st.videoPlaying))
            MediaBus.commands.tryEmit(MediaCommand(MediaAction.PAUSE))
    }

    /** Resume afterwards unless the user said pause/stop (or closed the video). */
    fun onConversationEnd() {
        conversing = false
        updateAnswer { AnswerLogic.conversationEnded(it, now) }
        videoMic.onConversationEnd()
        if (videoPolicy.onConversationEnd(screen is Screen.Video)) MediaBus.commands.tryEmit(MediaCommand(MediaAction.PLAY))
    }

    // ---- pinned panels ------------------------------------------------------------------------------

    fun refreshPinned() {
        pinnedJob?.cancel()
        if (!settings.current.configured) return
        pinnedJob = scope.launch {
            try {
                val panels = try { hub.pinnedPanels() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                AssistantState.update { it.copy(pinnedPanels = panels ?: it.pinnedPanels) }
            } catch (e: CancellationException) { throw e }
        }
    }

    /** Guest mode toggled: nothing of the previous mode may stay visible. */
    fun onGuestChanged(on: Boolean) {
        setScreen(null)
        pinnedJob?.cancel()
        AssistantState.update {
            it.copy(guest = on, card = null, inputText = "", outputText = "", pinnedPanels = emptyList(), screen = null, videoPlaying = false, answer = null, life = null)
        }
        refreshPinned()
    }

    fun shutdown() { pinnedJob?.cancel(); expiryJob?.cancel() }

    @Suppress("unused") val isConversing get() = conversing
    @Suppress("unused") private fun host(u: String) = UrlPolicy.host(u)
}
