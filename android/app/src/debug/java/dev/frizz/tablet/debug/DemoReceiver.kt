package dev.frizz.tablet.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.frizz.tablet.data.SettingsStore
import dev.frizz.tablet.net.PanelParsing
import dev.frizz.tablet.net.UiCard
import dev.frizz.tablet.service.AssistantState
import dev.frizz.tablet.service.Phase
import dev.frizz.tablet.service.Screen
import dev.frizz.tablet.service.TimerInfo
import dev.frizz.tablet.service.Weather
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sin

/**
 * Debug-only: force UI states for screenshots.
 * adb shell am broadcast -n dev.frizz.tablet/.debug.DemoReceiver -a dev.frizz.tablet.debug.DEMO --es state speaking [--es theme light] ...
 * state: idle | idle_full | listening | thinking | speaking | speaking_card | error | alarm | reminder | reader | video | web | panel_* | pinned ...
 *   ans_<weather|compare|recipe|schedule>[_talk]   answer elements while idle / while talking (extra `mood` overrides the mood)
 *   sheet_video                                    answer over a playing video;  mood_<warm|cool|fresh|sunny|calm|alert>[_talk]  mood only
 *   today | today_full                              home screen with the LifeOS card (full: also pinned panels and a card)
 *   extra `home` = "clock=large,position=right,..." applies set_home first (same logic as the tool); `reset_home` resets it
 * extras: shot <name> (PixelCopy to files/shots/<name>.png; pull with run-as), theme dark|light|system, , hub (url; also sets a dummy device key), use24h (bool)
 */
class DemoReceiver : BroadcastReceiver() {
    companion object {
        private var job: Job? = null
        private val scope = CoroutineScope(Dispatchers.Default)
    }

    override fun onReceive(ctx: Context, i: Intent) {
        val store = SettingsStore.get(ctx)
        var s = store.current
        i.getStringExtra("theme")?.let { s = s.copy(theme = it) }
        if (i.hasExtra("use24h")) s = s.copy(use24h = i.getBooleanExtra("use24h", true))
        i.getStringExtra("hub")?.let { s = s.copy(hubUrl = it, deviceKey = s.deviceKey.ifBlank { "demo" }) }
        if (s != store.current) store.save(s)

        if (i.getBooleanExtra("reset_home", false)) { s = store.current.copy(home = dev.frizz.tablet.data.HomeLook()); store.save(s) }
        i.getStringExtra("home")?.let { h ->
            val args = kotlinx.serialization.json.JsonObject(h.split(',').filter { '=' in it }.associate { kv ->
                val (k, v) = kv.split('=', limit = 2); k.trim() to kotlinx.serialization.json.JsonPrimitive(v.trim())
            })
            val r = dev.frizz.tablet.data.HomeLogic.apply(store.current.home, store.current.theme, args)
            if (r.ok) { store.save(store.current.copy(home = r.look, theme = r.theme)) } else android.util.Log.w("DemoReceiver", "home: ${r.error}")
        }
        i.getStringExtra("shot")?.let { DemoHooks.shot(it) }
        i.getStringExtra("guest")?.let { g -> s = s.copy(guestMode = g == "1"); store.save(s) }
        val st = i.getStringExtra("state") ?: return
        job?.cancel()
        val now = System.currentTimeMillis()
        val weather = Weather(21, "partly cloudy", 24, 15, "Berlin", now)
        val timers = listOf(TimerInfo(1, "Pasta", now + 7 * 60_000L + 20_000, 600), TimerInfo(2, "Laundry", now + 38 * 60_000L, 2400))
        val music = UiCard("now_playing", "Midnight City", "M83 · Hurry Up, We're Dreaming", "file:///android_asset/demo/art.png")
        val list = UiCard("list", "Shopping list", "4 items", items = listOf("Oat milk", "Basil", "Lemons", "Coffee beans"))
        val q = "What's on my shopping list for the weekend?"
        val a = "You have four things on the list: oat milk, basil, lemons and coffee beans. Want me to add anything else?"
        AssistantState.update {
            val base = it.copy(phase = Phase.IDLE, card = null, timers = emptyList(), alarmRinging = false, reminder = null, error = null,
                inputText = "", outputText = "", weather = weather, hubReachable = true, wakeWordActive = true, wakeWordLabel = "Hey Jarvis", status = "",
                screen = null, pinnedPanels = emptyList(), guest = false, answer = null, life = null)
            val talk = st.endsWith("_talk")
            val key = st.removeSuffix("_talk")
            fun answerOf(name: String, screenOpen: Boolean = false): dev.frizz.tablet.service.Answer {
                val panel = DemoData.answers.getValue(name)
                val mood = i.getStringExtra("mood")?.let { PanelParsing.moodOf(it) } ?: panel.mood
                return dev.frizz.tablet.service.Answer(panel.copy(mood = mood), mood, now, if (talk) null else now, sheetOpen = screenOpen)
            }
            val talking = base.copy(phase = Phase.SPEAKING, inputText = "What's the weather like?", outputText = "It is 21 degrees and partly cloudy in Berlin. Rain on Wednesday and Thursday.")
            val custom: dev.frizz.tablet.service.UiState? = when {
                key.startsWith("ans_") -> (if (talk) talking else base).copy(answer = answerOf(key.removePrefix("ans_")), timers = timers.take(1))
                key == "sheet_video" -> base.copy(phase = Phase.SPEAKING, outputText = "Here is the forecast.", screen = Screen.Video(i.getStringExtra("vid") ?: "jNQXAC9IVRw", "Me at the zoo", "jawed", null), answer = answerOf("weather", true))
                key.startsWith("mood_") -> {
                    val m = PanelParsing.moodOf(key.removePrefix("mood_"))
                    (if (talk) talking else base).copy(answer = dev.frizz.tablet.service.Answer(null, m, now, if (talk) null else now))
                }
                else -> null
            }
            custom ?: when (st) {
                "idle_full" -> base.copy(card = music, timers = timers)
                "idle_timer" -> base.copy(timers = timers)
                "listening" -> base.copy(phase = Phase.LISTENING, inputText = "What's on my shopping")
                "thinking" -> base.copy(phase = Phase.THINKING, inputText = q)
                "speaking" -> base.copy(phase = Phase.SPEAKING, inputText = q, outputText = a)
                "speaking_card" -> base.copy(phase = Phase.SPEAKING, inputText = q, outputText = "Here's your shopping list.", card = list)
                "music" -> base.copy(phase = Phase.SPEAKING, inputText = "Play something by M83", outputText = "Playing Midnight City.", card = music, timers = timers.take(1))
                "error" -> base.copy(phase = Phase.ERROR, error = "I can't reach the hub.")
                "pinned" -> base.copy(pinnedPanels = DemoData.pinned)
                "pinned_card" -> base.copy(pinnedPanels = DemoData.pinned, card = list, timers = timers.take(1))
                "guest" -> base.copy(guest = true)
                "today", "today_full" -> base.copy(
                    life = dev.frizz.tablet.data.LifeDay(
                        "ok", java.time.LocalDate.now().toString(),
                        listOf(dev.frizz.tablet.data.LifeBlock(now - 20 * 60_000L, "Deep work"), dev.frizz.tablet.data.LifeBlock(now + 70 * 60_000L, "Lunch")),
                        listOf("Protein", "Water plants", "Call mum", "Stretch"), 2,
                    ),
                    lifeAt = now,
                    pinnedPanels = if (st == "today_full") DemoData.pinned else emptyList(),
                    card = if (st == "today_full") UiCard("list", "LifeOS", items = listOf("Now: Deep work.", "Still left today: Protein.")) else null,
                )
                "reader" -> base.copy(screen = Screen.Article("The invisible craft of a good reading screen", "Notes on measure, leading and contrast", "file:///android_asset/demo/art.png", "https://example.com/essay", DemoData.articleText))
                "reader_speaking" -> base.copy(phase = Phase.SPEAKING, outputText = "Here is the essay. Say read it to me, or close.", screen = Screen.Article("The invisible craft of a good reading screen", "Notes on measure, leading and contrast", null, "https://example.com/essay", DemoData.articleText))
                "panel_trip" -> base.copy(screen = Screen.PanelView(DemoData.trip))
                "panel_week" -> base.copy(screen = Screen.PanelView(DemoData.week))
                "panel_recipe" -> base.copy(screen = Screen.PanelView(DemoData.recipe))
                "panel_habits" -> base.copy(phase = Phase.LISTENING, inputText = "tick meditate", screen = Screen.PanelView(DemoData.habits))
                "video" -> base.copy(screen = Screen.Video(i.getStringExtra("vid") ?: "jNQXAC9IVRw", "Me at the zoo", "jawed", null))
                "video_talking" -> base.copy(phase = Phase.SPEAKING, outputText = "Paused. What would you like?", screen = Screen.Video(i.getStringExtra("vid") ?: "jNQXAC9IVRw", "Me at the zoo", "jawed", null))
                "web" -> base.copy(screen = Screen.Web("https://example.com/", "Example"))
                "alarm" -> base.copy(alarmRinging = true, card = UiCard("text", "Timer done", "Pasta timer is finished"))
                "reminder" -> base.copy(reminder = "Call mum at six")
                else -> base
            }
        }
        job = scope.launch {
            while (true) {
                val t = System.nanoTime() / 1e9
                val ph = AssistantState.state.value.phase
                AssistantState.micLevel.value = if (ph == Phase.LISTENING) abs(sin(t * 7) * sin(t * 2.3)).toFloat() * 0.9f else 0f
                AssistantState.outLevel.value = if (ph == Phase.SPEAKING) abs(sin(t * 9) * sin(t * 1.7 + 1)).toFloat() * 0.9f else 0f
                delay(33)
            }
        }
    }
}
