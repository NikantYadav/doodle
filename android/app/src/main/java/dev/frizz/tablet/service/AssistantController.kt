package dev.frizz.tablet.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import dev.frizz.tablet.audio.FocusHelper
import dev.frizz.tablet.audio.MicStreamer
import dev.frizz.tablet.audio.PcmPlayer
import dev.frizz.tablet.audio.Sounds
import dev.frizz.tablet.data.NudgeLogic
import dev.frizz.tablet.data.NudgeSound
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.live.AudioGate
import dev.frizz.tablet.live.FunctionResponse
import dev.frizz.tablet.live.LiveException
import dev.frizz.tablet.live.LiveListener
import dev.frizz.tablet.live.LiveSession
import dev.frizz.tablet.live.ServerMessage
import dev.frizz.tablet.net.HubClient
import dev.frizz.tablet.net.HubException
import dev.frizz.tablet.net.KeyErrors
import dev.frizz.tablet.net.SessionInfo
import dev.frizz.tablet.net.SessionPrefetcher
import dev.frizz.tablet.net.SessionText
import dev.frizz.tablet.tools.ScreenTools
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
        /** Long enough for Spotify's first screen to come up and sign in. */
        private const val SPOTIFY_IN_FRONT_MS = 2_500L
        private const val MAX_RECONNECTS = 2
        private const val WEATHER_REFRESH_MS = 30 * 60_000L
        private val STALE_WHEN_LATE = setOf("panel", "mood", "keep", "text", "list", "song")
    }

    private val settings = SettingsStore.get(ctx)
    private val hub = HubClient({ settings.current.hubUrl }, { settings.current.deviceKey }, guestProvider = { settings.current.guestMode })
    private val sounds = Sounds(ctx)
    private val timers = TimerManager(scope, sounds)
    private val deviceTools = DeviceTools(ctx, timers)
    private val wake = WakeWordEngine(ctx)
    private val mic = MicStreamer()
    private val player = PcmPlayer()
    private val focus = FocusHelper(ctx)
    private val duck = dev.frizz.tablet.audio.DuckController(ctx, focus, scope)
    private var duckJob: Job? = null
    private val gate = AudioGate()
    private val screens = ScreenManager(scope, hub, settings) { text -> sendText(text) }
    private val screenTools = ScreenTools(screens)
    private val nowPlaying = dev.frizz.tablet.nowplaying.NowPlayingCoordinator(ctx, scope, settings)
    private val lyricsTool = dev.frizz.tablet.lyrics.LyricsTool(nowPlaying)
    private val prefetcher = SessionPrefetcher(
        scope, now = { System.currentTimeMillis() }, fetch = { hub.getSession(null) },
        fingerprint = { settings.current.let { it.hubUrl.trim() + "|" + it.deviceKey.trim() + "|" + it.guestMode } },
        enabled = { settings.current.configured && !stopRequestedForGood },
        log = { Log.i(TAG, it) },
    )

    private val playerWake = dev.frizz.tablet.tools.PlayerWake(::startSpotify)

    /** Key of the song the tablet was playing when the conversation began. */
    @Volatile private var songAtStart: String? = null
    private val songTool = dev.frizz.tablet.tools.SongTool(
        enabled = { settings.current.songId }, seconds = { settings.current.songSeconds },
        ownSong = { dev.frizz.tablet.tools.SongTool.ownSong(nowPlaying.tracker.state.value, songAtStart) },
        record = ::recordRoom, lookUp = { hub.recognize(it) },
    )

    @Volatile private var toolTargets: Map<String, String> = emptyMap()
    private val dispatcher = ToolDispatcher({ toolTargets }, { n, a ->
        if (n in ScreenTools.NAMES) screenTools.execute(n, a)
        else if (n == dev.frizz.tablet.lyrics.LyricsTool.NAME) lyricsTool.execute(a)
        else if (n == dev.frizz.tablet.tools.SongTool.NAME) songTool.execute()
        else deviceTools.execute(n, a)
    }, ::hubTool)

    @Volatile private var stopRequestedForGood = false
    /** Text from taps (panel rows, app say()) waiting for the socket; sent before the buffered audio. */
    private val pendingText = ArrayDeque<String>()
    @Volatile private var liveNow: LiveSession? = null
    private var settingsJob: Job? = null

    @Volatile private var sessionJob: Job? = null
    @Volatile private var stopRequested = false
    @Volatile private var micBlocked = false
    private var pollJob: Job? = null
    private var cardJob: Job? = null
    private var errorJob: Job? = null
    private var reminderJob: Job? = null
    private var weatherJob: Job? = null
    private val pendingReminders = ArrayDeque<String>()
    /** LifeOS nudges that arrived during a conversation; dropped if guest mode comes on. */
    private val pendingNudges = ArrayDeque<String>()
    /** Lowers other audio only while a nudge is spoken (separate from the conversation's focus). */
    private val nudgeFocus = FocusHelper(ctx)
    private var nudgeFocusJob: Job? = null
    /** Asks the reminder poll to run now, e.g. after a LifeOS setting changed. */
    private val pollNow = Channel<Unit>(Channel.CONFLATED)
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
        UiBus.handler = screens
        nowPlaying.start()
        val g0 = settings.current.guestMode
        AssistantState.update { it.copy(guest = g0) }
        if (settingsJob == null) settingsJob = scope.launch {
            var lastGuest = g0
            var lastNudges = settings.current.nudges
            settings.flow.collect { s ->
                if (s.nudges != lastNudges) {
                    lastNudges = s.nudges
                    if (!s.nudges.on) { pendingNudges.clear(); sounds.stopSpeaking() }
                    pollNow.trySend(Unit)
                }
                if (s.guestMode != lastGuest) {
                    lastGuest = s.guestMode
                    pendingText.clear()
                    if (s.guestMode) { pendingNudges.clear(); sounds.stopSpeaking() }   // nothing private for the guests
                    prefetcher.discard()
                    screens.onGuestChanged(s.guestMode)
                    nowPlaying.clearHubCard()
                    pollNow.trySend(Unit)
                } else prefetcher.poke()      // hub URL / key may have changed: a cached session of another hub is never used
            }
        }
        prefetcher.poke()
        duck.repairOnStart()
        if (duckJob == null) duckJob = scope.launch { AssistantState.state.map { it.phase }.distinctUntilChanged().collect { duck.onPhase(it) } }
        scope.launch { delay(1500); screens.refreshPinned() }
        if (pollJob == null) pollJob = scope.launch { pollReminders() }
        if (weatherJob == null) weatherJob = scope.launch { pollWeather() }
    }

    fun shutdown() {
        stopRequested = true
        stopRequestedForGood = true
        sessionJob?.cancel()
        settingsJob?.cancel(); settingsJob = null
        duckJob?.cancel(); duckJob = null
        prefetcher.shutdown(); screens.shutdown(); nowPlaying.shutdown(); duck.shutdown(); gate.clear()
        if (UiBus.handler === screens) UiBus.handler = null
        healthJob?.cancel(); healthJob = null
        wake.stop(); mic.stop(); player.stop()
        timers.shutdown()
        nudgeFocusJob?.cancel(); nudgeFocus.release()
        sounds.release()
        pollJob?.cancel(); weatherJob?.cancel(); weatherJob = null; pollJob = null
        AssistantState.update { it.copy(serviceRunning = false, wakeWordActive = false, phase = Phase.IDLE) }
    }

    /** Called when the UI (re)appears or settings changed. */
    fun ensure(fromUi: Boolean, reload: Boolean) {
        if (fromUi) nowPlaying.onUiResumed()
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

    /** SystemClock.elapsedRealtime() of the wake event / tap that started the running session (for the timing log). */
    @Volatile private var sessionT0 = 0L

    /**
     * Text from a panel row / generated app / reader list: sent to Frizz as if the user said it. Starts a session when none is
     * running; the text then waits for setupComplete and goes out before any buffered audio.
     */
    fun sendText(text: String) {
        val t = text.trim().take(500)
        if (t.isEmpty()) return
        val live = liveNow
        if (sessionActive && live != null && live.isOpen) { live.sendText(t); screens.turns.input(); touchActivity(); return }
        synchronized(pendingText) { pendingText.addLast(t) }
        if (!sessionActive) beginSession()
    }

    @Volatile private var activityTouch = 0L
    private fun touchActivity() { activityTouch = SystemClock.elapsedRealtime() }

    /** A song was started during this conversation (see MusicTools.startsMusic). */
    @Volatile private var musicStarted = false

    /** A song or video is playing because the user asked for it: do not listen to it, do not talk over it, end the conversation. */
    private val roomTaken get() = musicStarted || screens.videoHasTheRoom

    private fun actionOf(args: JsonObject) = (args["action"] as? kotlinx.serialization.json.JsonPrimitive)?.content

    private fun beginSession() {
        if (sessionActive) return
        val s = settings.current
        if (!s.configured) { fail("Hub URL / device key not set", speak = true); return }
        if (!hasMicPermission()) { fail("Microphone permission missing", speak = true); return }
        stopRequested = false
        musicStarted = false
        sessionRunning = true
        sessionT0 = SystemClock.elapsedRealtime()
        AssistantState.timings.value = SessionTimings(at = System.currentTimeMillis())
        // ATOMIC: a cancel (tap / stop) arriving before the coroutine starts must not skip the finally below, or
        // sessionRunning would stay true forever and the wake word would never be re-armed.
        sessionJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            try {
                songAtStart = nowPlaying.tracker.state.value               // before ducking, which may pause it
                    ?.takeIf { it.status == dev.frizz.tablet.nowplaying.Status.PLAYING }?.track?.key
                duck.begin(dev.frizz.tablet.audio.DuckMode.of(s.duckMode))   // first: before the chime, the mic and any network work
                wake.stop() // joins the wake thread -> AudioRecord released; only then does the session mic open
                sounds.stopSpeaking()
                gate.clear()
                screens.onConversationStart()         // before the mic opens: pauses a playing video
                // The session mic starts NOW, long before the socket is ready: speech is buffered (10 s) and flushed after setupComplete.
                val muteWhileSpeaking = s.muteWhileSpeaking
                val ok = mic.start(
                    onChunk = { buf, len -> if (!(muteWhileSpeaking && player.isPlaying) && !roomTaken) gate.offer(buf, len) },
                    onLevel = { lvl -> AssistantState.micLevel.value = lvl },
                )
                if (!ok) { fail("Microphone unavailable.", speak = true); return@launch }
                gate.mask(sounds.chime(true))          // the chime must not reach Gemini as speech
                AssistantState.update { it.copy(inputText = "", outputText = "", error = null, status = "", phase = Phase.LISTENING) }
                runSession()
            } finally {
                mic.stop(); player.stop(); gate.clear(); liveNow = null
                duck.end()                           // restores the music stream and releases focus, whatever ended the session
                AssistantState.update { it.copy(phase = if (it.phase == Phase.ERROR) it.phase else Phase.IDLE) }
                AssistantState.micLevel.value = 0f; AssistantState.outLevel.value = 0f
                sessionRunning = false
                if (!roomTaken) sounds.chime(false)  // no beep over the first seconds of a song or video
                synchronized(pendingText) { pendingText.clear() }
                screens.onConversationEnd()
                startWake()
                flushReminders()
                prefetcher.onSessionEnded()          // refill the one cached session now that this one is over
            }
        }
    }

    // ---- session ---------------------------------------------------------------------------------

    private sealed interface Ev {
        data class Msg(val m: ServerMessage) : Ev
        data class Closed(val code: Int, val reason: String, val err: Throwable?) : Ev
        data class ToolDone(val outcomes: List<ToolOutcome>, val turn: Int) : Ev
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

    private suspend fun fetchFresh(exclude: String?): SessionInfo = hub.getSession(exclude)

    private suspend fun runOnce(attempt: Int, excludeKey: String?): End {
        val s = settings.current
        val ch = Channel<Ev>(Channel.UNLIMITED)
        val t0 = sessionT0
        var liveTmp = LiveSession(hub.http)
        // No "Connecting": the user is already being heard (the mic is open and buffering), so the screen says Listening.
        AssistantState.update { it.copy(phase = if (it.phase == Phase.ERROR) it.phase else Phase.LISTENING) }

        // 1) the session: the prefetched one if there is one (never on a retry / key switch), else a fresh one
        val taken = if (attempt == 0 && excludeKey == null) prefetcher.take() else null
        var cached = taken != null
        var fetchMs = 0L
        var info: SessionInfo
        try {
            if (taken != null) info = taken.info
            else {
                val f0 = SystemClock.elapsedRealtime()
                info = fetchFresh(excludeKey)
                fetchMs = SystemClock.elapsedRealtime() - f0
            }
        } catch (e: HubException) {
            if (e.code == 401) fail("Hub rejected the device key.", speak = true)
            else if (e.code == 503 && e.message.orEmpty().contains("rate limited", ignoreCase = true))
                fail("All Gemini keys are rate limited right now.", speak = true)
            else if (attempt < MAX_RECONNECTS && e.code == 0) return End.RECONNECT
            else fail("I can't reach the hub.", speak = true)
            return End.DONE
        }

        // 2) the socket; a cached session that fails to open is dropped and ONE fresh session is fetched, silently
        val listener = object : LiveListener {
            override fun onServerMessage(msg: ServerMessage) { ch.trySend(Ev.Msg(msg)) }
            override fun onClosed(code: Int, reason: String, error: Throwable?) { ch.trySend(Ev.Closed(code, reason, error)) }
        }
        var freshRetried = false
        while (true) {
            toolTargets = info.toolTargets
            val setup = SessionText.withDate(info.setup, SessionText.dateLine(System.currentTimeMillis()))
            try {
                liveTmp.connect(info.wsUrl, setup, listener)
                break
            } catch (e: LiveException) {
                Log.w(TAG, "live connect failed (cached=$cached): ${e.message}")
                liveTmp.close()
                if (cached && !freshRetried) {
                    freshRetried = true; cached = false
                    val reportable = KeyErrors.isReportable(e.code, e.message)
                    if (reportable) reportKey(End.SWITCH_KEY(info.keyId, e.message.orEmpty(), e.code, info.model))
                    val f0 = SystemClock.elapsedRealtime()
                    try { info = fetchFresh(if (reportable) info.keyId else null) } catch (h: HubException) {
                        fail("I can't reach the hub.", speak = true); return End.DONE
                    }
                    fetchMs = SystemClock.elapsedRealtime() - f0
                    liveTmp = LiveSession(hub.http)
                    continue
                }
                if (KeyErrors.isReportable(e.code, e.message)) return End.SWITCH_KEY(info.keyId, e.message.orEmpty(), e.code, info.model)
                if (attempt < MAX_RECONNECTS) return End.RECONNECT
                fail("Couldn't connect to Gemini: ${e.message}", speak = true)
                return End.DONE
            }
        }
        val live = liveTmp
        liveNow = live
        val timings = SessionTimings(
            at = System.currentTimeMillis(), fetchMs = if (cached) null else fetchMs, cached = cached,
            socketOpenMs = (live.openedAt - t0).takeIf { live.openedAt > 0 }, setupCompleteMs = (live.setupAt - t0).takeIf { live.setupAt > 0 },
            serverTiming = info.serverTiming,
        )
        AssistantState.timings.value = timings
        Log.i(TAG, "session start: ${timings.summary()} serverTiming=${info.serverTiming}")

        // 3) flush: tapped text first, then the buffered speech in order, then live audio
        player.onLevel = { lvl -> AssistantState.outLevel.value = lvl }
        player.start()
        screens.turns.reset()
        synchronized(pendingText) { while (pendingText.isNotEmpty()) { live.sendText(pendingText.removeFirst()); screens.turns.input() } }
        val sock = live
        gate.attach { b, l -> sock.sendAudio(b, l) }

        var lastActivity = SystemClock.elapsedRealtime()      // idle time counts from setupComplete, never from the connection phase
        activityTouch = 0L
        var firstAudioLogged = false
        var lastInputAt = 0L
        var newTurn = false
        var turnComplete = false
        var outputStarted = false
        var toolsInFlight = 0
        var endRequestedAt = 0L
        var media = MediaRule.Turn()   // quiet: only media was asked for and it plays now: the reply is shown, not spoken
        val idleMs = s.idleTimeoutSec.coerceIn(5, 60) * 1000L
        AssistantState.update { it.copy(phase = if (it.phase == Phase.ERROR) it.phase else Phase.LISTENING) }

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
                    if (activityTouch > lastActivity) lastActivity = activityTouch
                    when (ev) {
                        is Ev.Msg -> {
                            val m = ev.m
                            if (m.inputTranscription != null || m.audio.isNotEmpty() || m.outputTranscription != null ||
                                m.toolCalls.isNotEmpty() || m.turnComplete || m.interrupted) gate.serverContent()
                            m.error?.let { err ->
                                if (KeyErrors.isReportable(0, err)) return@coroutineScope End.SWITCH_KEY(info.keyId, err, 0, info.model)
                            }
                            if (m.interrupted) {
                                screens.turns.interrupted()
                                player.flush()
                                lastActivity = now
                                AssistantState.update { it.copy(phase = Phase.LISTENING) }
                            }
                            m.inputTranscription?.let { t ->
                                screens.turns.input()
                                beginTurnIfNeeded()
                                lastInputAt = now; lastActivity = now; turnComplete = false
                                AssistantState.update { it.copy(inputText = (it.inputText + t), phase = Phase.LISTENING) }
                            }
                            if (m.audio.isNotEmpty() || m.outputTranscription != null) screens.turns.output()
                            if (m.audio.isNotEmpty()) {
                                beginTurnIfNeeded()
                                outputStarted = true; lastActivity = now; turnComplete = false
                                if (!media.quiet) m.audio.forEach { player.write(it) }
                                if (!firstAudioLogged) {
                                    firstAudioLogged = true
                                    val ft = AssistantState.timings.value?.copy(firstAudioMs = now - t0)
                                    if (ft != null) { AssistantState.timings.value = ft; Log.i(TAG, "first audio: ${ft.summary()}") }
                                }
                                if (!media.quiet) AssistantState.update { it.copy(phase = Phase.SPEAKING) }
                            }
                            m.outputTranscription?.let { t ->
                                beginTurnIfNeeded()
                                outputStarted = true; lastActivity = now
                                AssistantState.update { it.copy(outputText = it.outputText + t) }
                            }
                            if (m.turnComplete) {
                                turnComplete = true; newTurn = true; lastActivity = now
                                screens.turns.turnComplete(toolsInFlight + m.toolCalls.size)
                            }
                            if (m.toolCalls.isNotEmpty()) {
                                lastActivity = now
                                toolsInFlight += m.toolCalls.size
                                screens.turns.tool(m.toolCalls.map { it.name })
                                val askedIn = screens.turns.turn
                                media = MediaRule.onToolCalls(media, m.toolCalls.map { MediaRule.Call(it.name, actionOf(it.args)) })
                                AssistantState.update { it.copy(phase = Phase.THINKING) }
                                val calls = m.toolCalls
                                jobs += launch {
                                    val outcomes = calls.map { c -> async { dispatcher.dispatch(c.name, c.args) } }.awaitAll()
                                    live.sendToolResponse(calls.indices.map { i ->
                                        FunctionResponse(calls[i].id, calls[i].name, outcomes[i].response)
                                    })
                                    ch.trySend(Ev.ToolDone(outcomes, askedIn))
                                }
                            }
                            if (m.goAway) { Log.i(TAG, "goAway"); return@coroutineScope End.DONE }
                        }
                        is Ev.ToolDone -> {
                            toolsInFlight = (toolsInFlight - ev.outcomes.size).coerceAtLeast(0)
                            lastActivity = now
                            ev.outcomes.forEach { o ->
                                val c = o.ui ?: return@forEach
                                // A late result of a request the user has already talked over must not come back on screen.
                                if (ev.turn != screens.turns.turn && c.type in STALE_WHEN_LATE) return@forEach
                                if (!screens.handleCard(c)) { showCard(c); if (c.type != "now_playing") screens.noteToolCard(c) }
                            }
                            if (roomTaken) screens.turns.turnComplete(toolsInFlight)      // a song or video ends the exchange unspoken
                            if (ev.outcomes.any { it.endSession } && endRequestedAt == 0L) endRequestedAt = now
                            media = MediaRule.onToolsDone(media, roomTaken, toolsInFlight)
                            if (toolsInFlight == 0 && AssistantState.state.value.phase == Phase.THINKING)
                                AssistantState.update { it.copy(phase = if (media.quiet) Phase.IDLE else Phase.LISTENING) }
                        }
                        is Ev.Closed -> {
                            Log.i(TAG, "closed ${ev.code} ${ev.reason}")
                            if (endRequestedAt != 0L || roomTaken) return@coroutineScope End.DONE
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

                            // A song or video plays: hand the room to it. The short wait lets a second request of the same sentence finish.
                            if (roomTaken && endRequestedAt == 0L && toolsInFlight == 0) endRequestedAt = now
                            if (endRequestedAt != 0L) {
                                // stop_listening: let the farewell finish, then close.
                                if ((!playing && toolsInFlight == 0 && now - maxOf(endRequestedAt, player.lastActivityAt) > 1500) ||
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
                    // After every event: once the new request is being answered, the previous one's screen goes.
                    if (screens.turns.shouldSettle(toolsInFlight)) screens.settle()
                }
                End.DONE
            } finally {
                ticker.cancel()
                jobs.forEach { it.cancel() }
                gate.detach()           // the mic keeps running: buffered / unacknowledged speech survives a reconnect or key switch
                if (liveNow === live) liveNow = null
                live.close()
                player.stop()
                ch.close()
            }
        }
    }

    // ---- tools / ui ----------------------------------------------------------------------------------

    private suspend fun hubTool(name: String, args: JsonObject): ToolOutcome {
        val r = playerWake.call(name, actionOf(args)) { hub.callTool(name, args) }
        val resp: JsonObject = when {
            r.error != null -> errorJson(r.error)
            r.result != null -> r.result
            else -> buildJsonObject { put("ok", true) }
        }
        if (name == "manage_panels") screens.refreshPinned()
        duck.noteTool(name)
        if (r.error == null && resp["error"] == null && dev.frizz.tablet.audio.MusicTools.startsMusic(name, actionOf(args))) {
            musicStarted = true
            duck.end()                           // full volume from the first second, not when the conversation closes
        }
        return ToolOutcome(resp, r.ui)
    }

    /** Opens Spotify so that it signs in as a player, then puts Frizz back in front. */
    private suspend fun startSpotify(): Boolean {
        val spotify = ctx.packageManager.getLaunchIntentForPackage("com.spotify.music") ?: return false
        // Without "Display over other apps" Android blocks starting apps from the background, so we could not come back.
        if (!dev.frizz.tablet.ui.Perms.overlay(ctx)) return false
        return try {
            Log.i(TAG, "no Spotify player: starting Spotify")
            ctx.startActivity(spotify.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            delay(SPOTIFY_IN_FRONT_MS)
            ctx.startActivity(
                Intent(ctx, dev.frizz.tablet.ui.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            )
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not start Spotify", e)
            false
        }
    }

    /** identify_song: lets Frizz finish talking, then records the room while the screen says so. */
    private suspend fun recordRoom(ms: Int): ByteArray? {
        withTimeoutOrNull(3_000) { while (player.isPlaying) delay(100) }
        val listening = UiCard("text", "Listening to the music…")
        showCard(listening)
        return try {
            mic.recordRaw(ms) { AssistantState.micLevel.value = it }
        } finally {
            AssistantState.update { if (it.card === listening) it.copy(card = null) else it }
        }
    }

    private fun showCard(card: UiCard) {
        // The hub's now_playing card is only a placeholder: the media session decides what the screen shows.
        if (card.type == "now_playing") { nowPlaying.onHubCard(card); return }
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
                    val resp = hub.events(since, NudgeLogic.query(settings.current.nudges))
                    settings.eventsSince = resp.now
                    val s = settings.current
                    AssistantState.update {
                        // Checked again here: guest mode may have come on while the request was under way.
                        it.copy(hubReachable = true, life = resp.life?.takeUnless { _ -> s.guestMode }, lifeAt = System.currentTimeMillis())
                    }
                    val fresh = resp.events.filter { it.id.isEmpty() || seenEvents.add(it.id) }
                    while (seenEvents.size > 200) seenEvents.remove(seenEvents.first())
                    if (fresh.isNotEmpty()) settings.seenEventIds = seenEvents.toList()
                    val (nudges, reminders) = fresh.partition { it.type == "lifeos" }
                    reminders.forEach { onReminder(it.text) }
                    // Together they are one announcement: one chime, one card.
                    onNudges(nudges.filter { it.at >= settings.nudgesNotBefore }.map { it.text })
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "poll failed: ${e.message}")
                AssistantState.update { it.copy(hubReachable = false) }
            }
            withTimeoutOrNull(30_000) { pollNow.receive() }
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

    /**
     * Something from LifeOS that nobody asked for: a card and, as chosen in Settings, a chime or a spoken line. Never a
     * full-screen alert to dismiss. [mediaStarting]: a song or video was just asked for and may not be audible yet.
     */
    private fun onNudges(texts: List<String>, mediaStarting: Boolean = false) {
        val s = settings.current
        // Checked here too: the request may have left before guest mode or the switch changed.
        if (texts.isEmpty() || s.guestMode || !s.nudges.on) return
        if (sessionActive) { pendingNudges.addAll(texts); return }
        val spoken = texts.joinToString(" ")
        val lines = spoken.split(Regex("(?<=\\.) "))
        showCard(if (lines.size > 1) UiCard("list", "LifeOS", items = lines) else UiCard("text", "LifeOS", spoken))
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        // Our own voice counts as "music" to Android, so a nudge still being spoken is not mistaken for media.
        val playing = mediaStarting || AssistantState.state.value.videoPlaying || (!sounds.speaking && am.isMusicActive)
        when (NudgeLogic.sound(s.nudges, playing)) {
            NudgeSound.SILENT -> Unit
            NudgeSound.CHIME -> sounds.chime(true)
            NudgeSound.VOICE -> {
                if (playing) nudgeFocus.request(dev.frizz.tablet.audio.FocusKind.MAY_DUCK)
                sounds.chime(true); sounds.speak(spoken)
                if (playing) {
                    nudgeFocusJob?.cancel()
                    nudgeFocusJob = scope.launch {
                        withTimeoutOrNull(60_000) { do delay(500) while (sounds.speaking) }
                        nudgeFocus.release()
                    }
                }
            }
        }
    }

    private fun announce(text: String) { sounds.chime(true); sounds.speak("Reminder. $text") }

    private fun flushReminders() {
        while (pendingReminders.isNotEmpty()) announce(pendingReminders.removeFirst())
        val waiting = pendingNudges.toList()
        pendingNudges.clear()
        onNudges(waiting, mediaStarting = roomTaken)
    }
}
