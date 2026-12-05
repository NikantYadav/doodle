package dev.frizz.tablet.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import dev.frizz.tablet.audio.MicStreamer
import dev.frizz.tablet.audio.PcmPlayer
import dev.frizz.tablet.audio.Sounds
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.live.FunctionResponse
import dev.frizz.tablet.live.LiveException
import dev.frizz.tablet.live.LiveListener
import dev.frizz.tablet.live.LiveSession
import dev.frizz.tablet.live.ServerMessage
import dev.frizz.tablet.net.HubClient
import dev.frizz.tablet.net.HubException
import dev.frizz.tablet.net.UiCard
import dev.frizz.tablet.tools.DeviceTools
import dev.frizz.tablet.tools.TimerManager
import dev.frizz.tablet.tools.ToolDispatcher
import dev.frizz.tablet.tools.ToolOutcome
import dev.frizz.tablet.tools.errorJson
import dev.frizz.tablet.wake.WakeWordEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Orchestrates wake word -> Gemini Live session -> tools -> back to wake word.
 * Owns every audio resource so that the wake word engine and the session AudioRecord never hold the mic together.
 */
class AssistantController(private val ctx: Context, private val scope: CoroutineScope) {
    companion object {
        private const val TAG = "AssistantController"
        private const val MAX_RECONNECTS = 2
    }

    private val settings = SettingsStore.get(ctx)
    private val hub = HubClient({ settings.current.hubUrl }, { settings.current.deviceKey })
    private val sounds = Sounds(ctx)
    private val timers = TimerManager(scope, sounds)
    private val deviceTools = DeviceTools(ctx, timers)
    private val wake = WakeWordEngine(ctx)
    private val mic = MicStreamer()
    private val player = PcmPlayer()

    @Volatile private var toolTargets: Map<String, String> = emptyMap()
    private val dispatcher = ToolDispatcher({ toolTargets }, deviceTools::execute, ::hubTool)

    @Volatile private var sessionJob: Job? = null
    @Volatile private var stopRequested = false
    @Volatile private var micBlocked = false
    private var pollJob: Job? = null
    private var cardJob: Job? = null
    private var errorJob: Job? = null
    private val pendingReminders = ArrayDeque<String>()
    private val seenEvents = LinkedHashSet<String>().also { it.addAll(settings.seenEventIds) }

    @Volatile private var sessionRunning = false
    private val sessionActive get() = sessionRunning

    // ---- lifecycle -------------------------------------------------------------------------------

    fun start() {
        sounds.init()
        AssistantState.update { it.copy(serviceRunning = true) }
        startWake()
        if (pollJob == null) pollJob = scope.launch { pollReminders() }
    }

    fun shutdown() {
        stopRequested = true
        sessionJob?.cancel()
        wake.stop(); mic.stop(); player.stop()
        timers.shutdown()
        sounds.release()
        pollJob?.cancel()
        AssistantState.update { it.copy(serviceRunning = false, wakeWordActive = false, phase = Phase.IDLE) }
    }

    /** Called when the UI (re)appears or settings changed. */
    fun ensure(fromUi: Boolean, reload: Boolean) {
        if (sessionActive) return
        if (reload || (fromUi && micBlocked) || !wake.isRunning) {
            wake.stop()
            micBlocked = false
            startWake()
        }
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startWake() {
        if (sessionActive) return
        val s = settings.current
        AssistantState.update { it.copy(wakeWordActive = false, wakeWordLabel = "") }
        when {
            !s.configured -> setStatus("Open settings to enter hub URL and device key")
            !hasMicPermission() -> setStatus("Microphone permission needed")
            !s.wakeWordEnabled -> setStatus("Tap-to-talk only (wake word is off)")
            else -> {
                val err = wake.start(s, onSilent = {
                    micBlocked = true
                    setStatus("Microphone blocked by Android (service started from boot). Open the app once.")
                }) { scope.launch { onWakeWord() } }
                if (err != null) setStatus(err)
                else {
                    AssistantState.update { it.copy(wakeWordActive = true, wakeWordLabel = wake.label) }
                    setStatus("")
                }
            }
        }
    }

    private fun setStatus(msg: String) = AssistantState.update { it.copy(status = msg) }

    // ---- user commands ----------------------------------------------------------------------------

    private suspend fun onWakeWord() { if (!sessionActive) beginSession() }

    /** Tap-to-talk: starts a session, or ends the running one. */
    fun tapToTalk() {
        if (sessionActive) { requestStop() } else if (timersRinging()) dismissAlarm() else beginSession()
    }

    private fun timersRinging() = AssistantState.state.value.alarmRinging

    fun dismissAlarm() = timers.dismissAlarm()
    fun requestStop() { stopRequested = true; sessionJob?.cancel() }

    private fun beginSession() {
        if (sessionActive) return
        val s = settings.current
        if (!s.configured) { fail("Hub URL / device key not set", speak = true); return }
        if (!hasMicPermission()) { fail("Microphone permission missing", speak = true); return }
        stopRequested = false
        sessionRunning = true
        sessionJob = scope.launch {
            wake.stop() // joins the wake thread -> AudioRecord released
            sounds.stopSpeaking()
            sounds.chime(true)
            AssistantState.update { it.copy(inputText = "", outputText = "", error = null, status = "") }
            try {
                runSession()
            } finally {
                mic.stop(); player.stop()
                AssistantState.update { it.copy(phase = Phase.IDLE, micLevel = 0f) }
                sessionRunning = false
                sounds.chime(false)
                startWake()
                flushReminders()
            }
        }
    }

    // ---- session ---------------------------------------------------------------------------------

    private sealed interface Ev {
        data class Msg(val m: ServerMessage) : Ev
        data class Closed(val code: Int, val reason: String, val err: Throwable?) : Ev
        data class ToolDone(val outcomes: List<ToolOutcome>) : Ev
        data object Tick : Ev
    }

    private enum class End { DONE, RECONNECT }

    private suspend fun runSession() {
        var attempts = 0
        while (true) {
            val r = try {
                runOnce(attempts)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "session failed", e)
                fail("Session error: ${e.message}", speak = true)
                End.DONE
            }
            if (r == End.DONE) return
            if (++attempts > MAX_RECONNECTS) { fail("I lost the connection to Gemini.", speak = true); return }
            setStatus("Reconnecting…")
            delay(800L * attempts)
        }
    }

    private suspend fun runOnce(attempt: Int): End {
        val s = settings.current
        val ch = Channel<Ev>(Channel.UNLIMITED)
        val live = LiveSession(hub.http)
        AssistantState.update { it.copy(phase = Phase.CONNECTING) }

        val info = try { hub.getSession() } catch (e: HubException) {
            if (e.code == 401) fail("Hub rejected the device key.", speak = true)
            else if (attempt < MAX_RECONNECTS && e.code == 0) return End.RECONNECT
            else fail("I can't reach the hub.", speak = true)
            return End.DONE
        }
        toolTargets = info.toolTargets

        try {
            live.connect(info.wsUrl, info.setup, object : LiveListener {
                override fun onServerMessage(msg: ServerMessage) { ch.trySend(Ev.Msg(msg)) }
                override fun onClosed(code: Int, reason: String, error: Throwable?) { ch.trySend(Ev.Closed(code, reason, error)) }
            })
        } catch (e: LiveException) {
            Log.w(TAG, "live connect failed: ${e.message}")
            if (attempt < MAX_RECONNECTS) return End.RECONNECT
            fail("Couldn't connect to Gemini: ${e.message}", speak = true)
            return End.DONE
        }

        player.start()
        val muteWhileSpeaking = s.muteWhileSpeaking
        val ok = mic.start(
            onChunk = { buf, len ->
                if (!(muteWhileSpeaking && player.isPlaying)) live.sendAudio(buf, len)
            },
            onLevel = { lvl -> AssistantState.update { it.copy(micLevel = lvl) } },
        )
        if (!ok) { live.close(); fail("Microphone unavailable.", speak = true); return End.DONE }

        var lastActivity = SystemClock.elapsedRealtime()
        var lastInputAt = 0L
        var newTurn = false
        var turnComplete = false
        var outputStarted = false
        var toolsInFlight = 0
        var endRequestedAt = 0L
        val idleMs = s.idleTimeoutSec.coerceIn(5, 60) * 1000L
        AssistantState.update { it.copy(phase = Phase.LISTENING) }

        fun beginTurnIfNeeded() {
            if (newTurn) {
                newTurn = false; outputStarted = false
                AssistantState.update { it.copy(inputText = "", outputText = "") }
            }
        }

        return coroutineScope {
            val jobs = mutableListOf<Job>()
            val ticker = launch { while (isActive) { delay(300); ch.trySend(Ev.Tick) } }
            try {
                for (ev in ch) {
                    val now = SystemClock.elapsedRealtime()
                    when (ev) {
                        is Ev.Msg -> {
                            val m = ev.m
                            if (m.interrupted) {
                                player.flush()
                                lastActivity = now
                                AssistantState.update { it.copy(phase = Phase.LISTENING) }
                            }
                            m.inputTranscription?.let { t ->
                                beginTurnIfNeeded()
                                lastInputAt = now; lastActivity = now; turnComplete = false
                                AssistantState.update { it.copy(inputText = (it.inputText + t), phase = Phase.LISTENING) }
                            }
                            if (m.audio.isNotEmpty()) {
                                beginTurnIfNeeded()
                                outputStarted = true; lastActivity = now; turnComplete = false
                                m.audio.forEach { player.write(it) }
                                AssistantState.update { it.copy(phase = Phase.SPEAKING) }
                            }
                            m.outputTranscription?.let { t ->
                                beginTurnIfNeeded()
                                outputStarted = true; lastActivity = now
                                AssistantState.update { it.copy(outputText = it.outputText + t) }
                            }
                            if (m.turnComplete) { turnComplete = true; newTurn = true; lastActivity = now }
                            if (m.toolCalls.isNotEmpty()) {
                                lastActivity = now
                                toolsInFlight += m.toolCalls.size
                                AssistantState.update { it.copy(phase = Phase.THINKING) }
                                val calls = m.toolCalls
                                jobs += launch {
                                    val outcomes = calls.map { c -> async { dispatcher.dispatch(c.name, c.args) } }.awaitAll()
                                    live.sendToolResponse(calls.indices.map { i ->
                                        FunctionResponse(calls[i].id, calls[i].name, outcomes[i].response)
                                    })
                                    ch.trySend(Ev.ToolDone(outcomes))
                                }
                            }
                            if (m.goAway) { Log.i(TAG, "goAway"); return@coroutineScope End.DONE }
                        }
                        is Ev.ToolDone -> {
                            toolsInFlight = (toolsInFlight - ev.outcomes.size).coerceAtLeast(0)
                            lastActivity = now
                            ev.outcomes.forEach { o -> o.ui?.let { showCard(it) } }
                            if (ev.outcomes.any { it.endSession } && endRequestedAt == 0L) endRequestedAt = now
                            if (toolsInFlight == 0 && AssistantState.state.value.phase == Phase.THINKING)
                                AssistantState.update { it.copy(phase = Phase.LISTENING) }
                        }
                        is Ev.Closed -> {
                            Log.i(TAG, "closed ${ev.code} ${ev.reason}")
                            if (endRequestedAt != 0L) return@coroutineScope End.DONE
                            return@coroutineScope if (ev.err != null || ev.code !in 1000..1001) End.RECONNECT else End.DONE
                        }
                        Ev.Tick -> {
                            val playing = player.isPlaying
                            val st = AssistantState.state.value
                            if (playing && st.phase != Phase.SPEAKING && st.phase != Phase.THINKING)
                                AssistantState.update { it.copy(phase = Phase.SPEAKING) }
                            else if (!playing && st.phase == Phase.SPEAKING)
                                AssistantState.update { it.copy(phase = Phase.LISTENING) }
                            else if (st.phase == Phase.LISTENING && toolsInFlight == 0 && !outputStarted &&
                                lastInputAt != 0L && now - lastInputAt > 1200
                            ) AssistantState.update { it.copy(phase = Phase.THINKING) }

                            if (endRequestedAt != 0L) {
                                // stop_listening: let the farewell finish, then close.
                                if ((!playing && now - maxOf(endRequestedAt, player.lastActivityAt) > 1500) ||
                                    now - endRequestedAt > 8000
                                ) return@coroutineScope End.DONE
                            } else {
                                val last = maxOf(lastActivity, player.lastActivityAt)
                                if (toolsInFlight == 0 && !playing && now - last > idleMs) {
                                    Log.i(TAG, "idle timeout (turnComplete=$turnComplete)")
                                    return@coroutineScope End.DONE
                                }
                            }
                        }
                    }
                }
                End.DONE
            } finally {
                ticker.cancel()
                jobs.forEach { it.cancel() }
                mic.stop()
                live.close()
                player.stop()
                ch.close()
            }
        }
    }

    // ---- tools / ui ----------------------------------------------------------------------------------

    private suspend fun hubTool(name: String, args: JsonObject): ToolOutcome {
        val r = hub.callTool(name, args)
        val resp: JsonObject = when {
            r.error != null -> errorJson(r.error)
            r.result != null -> r.result
            else -> buildJsonObject { put("ok", true) }
        }
        return ToolOutcome(resp, r.ui)
    }

    private fun showCard(card: UiCard) {
        AssistantState.update { it.copy(card = card) }
        cardJob?.cancel()
        val ttl = if (card.type == "now_playing") 15 * 60_000L else 2 * 60_000L
        cardJob = scope.launch { delay(ttl); AssistantState.update { it.copy(card = null) } }
    }

    private fun fail(msg: String, speak: Boolean) {
        Log.w(TAG, "fail: $msg")
        AssistantState.update { it.copy(phase = Phase.ERROR, error = msg) }
        if (speak) sounds.speak(msg.substringBefore(":").trim().let { if (it.length > 80) "Sorry, something went wrong." else it })
        errorJob?.cancel()
        errorJob = scope.launch {
            delay(8000)
            AssistantState.update { if (it.phase == Phase.ERROR) it.copy(phase = Phase.IDLE, error = null) else it }
        }
    }

    // ---- reminders -----------------------------------------------------------------------------------

    private suspend fun pollReminders() {
        delay(3000)
        while (scope.isActive) {
            try {
                if (settings.current.configured) {
                    val since = settings.eventsSince.takeIf { it > 0 } ?: System.currentTimeMillis()
                    val resp = hub.events(since)
                    settings.eventsSince = resp.now
                    AssistantState.update { it.copy(hubReachable = true) }
                    val fresh = resp.events.filter { it.id.isEmpty() || seenEvents.add(it.id) }
                    while (seenEvents.size > 200) seenEvents.remove(seenEvents.first())
                    if (fresh.isNotEmpty()) settings.seenEventIds = seenEvents.toList()
                    fresh.forEach { onReminder(it.text) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "poll failed: ${e.message}")
                AssistantState.update { it.copy(hubReachable = false) }
            }
            delay(30_000)
        }
    }

    private fun onReminder(text: String) {
        showCard(UiCard("text", "Reminder", text))
        if (sessionActive) { pendingReminders.addLast(text); return }
        announce(text)
    }

    private fun announce(text: String) { sounds.chime(true); sounds.speak("Reminder. $text") }

    private fun flushReminders() {
        while (pendingReminders.isNotEmpty()) announce(pendingReminders.removeFirst())
    }
}
