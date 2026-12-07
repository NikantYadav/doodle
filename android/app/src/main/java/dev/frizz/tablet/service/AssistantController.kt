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
import dev.frizz.tablet.net.KeyErrors
import dev.frizz.tablet.net.UiCard
import dev.frizz.tablet.net.WeatherParsing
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
import kotlinx.coroutines.withTimeoutOrNull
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
        private const val WEATHER_REFRESH_MS = 30 * 60_000L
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
    private var reminderJob: Job? = null
    private var weatherJob: Job? = null
    private val pendingReminders = ArrayDeque<String>()
    private val seenEvents = LinkedHashSet<String>().also { it.addAll(settings.seenEventIds) }

    @Volatile private var sessionRunning = false
    private val sessionActive get() = sessionRunning

    // ---- lifecycle -------------------------------------------------------------------------------

    /** Last status text that came from the wake listener's health (so it is cleared again when the listener recovers). */
    private var wakeStatusText = ""
    private var healthJob: Job? = null

    fun start() {
        sounds.init()
        AssistantState.update { it.copy(serviceRunning = true) }
        // The UI's "listening" state follows what the listener REALLY does (frames flowing), not that start() returned.
        if (healthJob == null) healthJob = scope.launch {
            wake.health.collect { h ->
                AssistantState.update {
                    val st = when {
                        h.userMessage.isNotEmpty() -> h.userMessage
                        it.status == wakeStatusText -> ""
                        else -> it.status
                    }
                    wakeStatusText = h.userMessage
                    it.copy(wakeWordActive = h.listening, wakeWordLabel = if (h.listening) h.label else "", status = st)
                }
            }
        }
        startWake()
        if (pollJob == null) pollJob = scope.launch { pollReminders() }
        if (weatherJob == null) weatherJob = scope.launch { pollWeather() }
    }

    fun shutdown() {
        stopRequested = true
        sessionJob?.cancel()
        healthJob?.cancel(); healthJob = null
        wake.stop(); mic.stop(); player.stop()
        timers.shutdown()
        sounds.release()
        pollJob?.cancel(); weatherJob?.cancel(); weatherJob = null; pollJob = null
        AssistantState.update { it.copy(serviceRunning = false, wakeWordActive = false, phase = Phase.IDLE) }
    }

    /** Called when the UI (re)appears or settings changed. */
    fun ensure(fromUi: Boolean, reload: Boolean) {
        if (sessionActive) return
        if (fromUi && !reload) wake.kick("app came to the foreground")   // reopens a dead/silenced listener right away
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
        when {
            !s.configured -> setStatus("Open settings to enter hub URL and device key")
            !hasMicPermission() -> setStatus("Microphone permission needed")
            !s.wakeWordEnabled -> setStatus("Tap-to-talk only (wake word is off)")
            else -> {
                val err = wake.start(s, onSilent = {
                    micBlocked = true
                    setStatus("Microphone blocked by Android (service started from boot). Open the app once.")
                }) { scope.launch { onWakeWord() } }
                // The supervisor keeps retrying on failure; wake.health drives wakeWordActive and the status text.
                if (err != null) Log.w(TAG, "wake start: $err")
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

    fun dismissAlarm() {
        timers.dismissAlarm()
        reminderJob?.cancel()
        AssistantState.update { it.copy(reminder = null) }
    }
    fun requestStop() { stopRequested = true; sessionJob?.cancel() }

    private fun beginSession() {
        if (sessionActive) return
        val s = settings.current
        if (!s.configured) { fail("Hub URL / device key not set", speak = true); return }
        if (!hasMicPermission()) { fail("Microphone permission missing", speak = true); return }
        stopRequested = false
        sessionRunning = true
        // ATOMIC: a cancel (tap / stop) arriving before the coroutine starts must not skip the finally below, or
        // sessionRunning would stay true forever and the wake word would never be re-armed.
        sessionJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            wake.stop() // joins the wake thread -> AudioRecord released
            sounds.stopSpeaking()
            sounds.chime(true)
            AssistantState.update { it.copy(inputText = "", outputText = "", error = null, status = "") }
            try {
                runSession()
            } finally {
                mic.stop(); player.stop()
                AssistantState.update { it.copy(phase = Phase.IDLE) }
                AssistantState.micLevel.value = 0f; AssistantState.outLevel.value = 0f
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

    private sealed interface End {
        data object DONE : End
        data object RECONNECT : End

        /** Gemini refused this session because of the API key (quota / rate limit / invalid): report it, use another key. */
        data class SWITCH_KEY(val keyId: String?, val error: String, val code: Int, val model: String? = null) : End
    }

    private suspend fun runSession() {
        var attempts = 0          // shared by plain reconnects AND key switches: never more than MAX_RECONNECTS retries
        var excludeKey: String? = null
        while (true) {
            val r = try {
                runOnce(attempts, excludeKey)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "session failed", e)
                fail("Session error: ${e.message}", speak = true)
                End.DONE
            }
            if (r == End.DONE) return
            var switching = false
            if (r is End.SWITCH_KEY) {
                reportKey(r)
                switching = r.keyId != null
                // A model-not-found error blames the model, not the key: keep the key, the hub picks the next model.
                excludeKey = if (KeyErrors.isModelError(r.error) && !KeyErrors.isKeyError(r.code, r.error)) null else r.keyId
            }
            if (++attempts > MAX_RECONNECTS) {
                if (r is End.SWITCH_KEY) fail("Gemini is rate limited right now.", speak = true)
                else fail("I lost the connection to Gemini.", speak = true)
                return
            }
            setStatus(if (switching) "Switching Gemini key…" else "Reconnecting…")
            delay(800L * attempts)
        }
    }

    /** Best effort and bounded: the retry must never wait on (or fail because of) the report. */
    private suspend fun reportKey(r: End.SWITCH_KEY) {
        val id = r.keyId ?: return  // older hub without key ids: nothing to report
        Log.i(TAG, "reporting key $id: ${KeyErrors.sanitize(r.error).take(120)}")
        try {
            withTimeoutOrNull(4000) { hub.reportKey(id, r.error, r.code, r.model) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "key report failed: ${e.message}")
        }
    }

    private suspend fun runOnce(attempt: Int, excludeKey: String?): End {
        val s = settings.current
        val ch = Channel<Ev>(Channel.UNLIMITED)
        val live = LiveSession(hub.http)
        AssistantState.update { it.copy(phase = Phase.CONNECTING) }

        val info = try { hub.getSession(excludeKey) } catch (e: HubException) {
            if (e.code == 401) fail("Hub rejected the device key.", speak = true)
            else if (e.code == 503 && e.message.orEmpty().contains("rate limited", ignoreCase = true))
                fail("All Gemini keys are rate limited right now.", speak = true)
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
            if (KeyErrors.isReportable(e.code, e.message)) return End.SWITCH_KEY(info.keyId, e.message.orEmpty(), e.code, info.model)
            if (attempt < MAX_RECONNECTS) return End.RECONNECT
            fail("Couldn't connect to Gemini: ${e.message}", speak = true)
            return End.DONE
        }

        player.onLevel = { lvl -> AssistantState.outLevel.value = lvl }
        player.start()
        val muteWhileSpeaking = s.muteWhileSpeaking
        val ok = mic.start(
            onChunk = { buf, len ->
                if (!(muteWhileSpeaking && player.isPlaying)) live.sendAudio(buf, len)
            },
            onLevel = { lvl -> AssistantState.micLevel.value = lvl },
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
                            m.error?.let { err ->
                                if (KeyErrors.isReportable(0, err)) return@coroutineScope End.SWITCH_KEY(info.keyId, err, 0, info.model)
                            }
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
                            val closeText = listOfNotNull(ev.reason, ev.err?.message).joinToString(" ")
                            if (KeyErrors.isReportable(ev.code, closeText))
                                return@coroutineScope End.SWITCH_KEY(info.keyId, closeText, ev.code, info.model)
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

    /** Weather glance for the home screen: hub tool get_weather, refreshed every 30 min (retry after 2 min on failure). */
    private suspend fun pollWeather() {
        delay(2500)
        while (scope.isActive) {
            var next = WEATHER_REFRESH_MS
            try {
                if (settings.current.configured && !sessionActive) {
                    val r = hub.callTool("get_weather", JsonObject(emptyMap()))
                    val w = WeatherParsing.parse(r.result, System.currentTimeMillis())
                    if (w != null) AssistantState.update { it.copy(weather = w) } else next = 2 * 60_000L
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "weather failed: ${e.message}"); next = 2 * 60_000L
            }
            delay(next)
        }
    }

    private fun onReminder(text: String) {
        showCard(UiCard("text", "Reminder", text))
        AssistantState.update { it.copy(reminder = text) }
        reminderJob?.cancel()
        reminderJob = scope.launch { delay(90_000); AssistantState.update { it.copy(reminder = null) } }
        if (sessionActive) { pendingReminders.addLast(text); return }
        announce(text)
    }

    private fun announce(text: String) { sounds.chime(true); sounds.speak("Reminder. $text") }

    private fun flushReminders() {
        while (pendingReminders.isNotEmpty()) announce(pendingReminders.removeFirst())
    }
}
