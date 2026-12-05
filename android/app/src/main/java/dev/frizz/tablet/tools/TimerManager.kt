package dev.frizz.tablet.tools

import android.os.SystemClock
import dev.frizz.tablet.audio.Sounds
import dev.frizz.tablet.service.AssistantState
import dev.frizz.tablet.service.TimerInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** In-app countdown timers; on expiry rings the alarm, announces via TTS and shows a card. */
class TimerManager(private val scope: CoroutineScope, private val sounds: Sounds) {
    private val jobs = HashMap<Int, Job>()
    private var nextId = 1
    private var alarmJob: Job? = null

    @Synchronized
    fun start(seconds: Int, label: String): TimerInfo {
        val id = nextId++
        val info = TimerInfo(id, label, System.currentTimeMillis() + seconds * 1000L, seconds)
        AssistantState.update { it.copy(timers = it.timers + info) }
        jobs[id] = scope.launch {
            val deadline = SystemClock.elapsedRealtime() + seconds * 1000L
            while (true) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) break
                delay(minOf(left, 500))
            }
            fire(info)
        }
        return info
    }

    /** Cancels timers matching [label] (all when null/blank). Returns how many were cancelled. */
    @Synchronized
    fun cancel(label: String? = null): Int {
        val victims = AssistantState.state.value.timers.filter {
            label.isNullOrBlank() || it.label.contains(label, ignoreCase = true)
        }
        victims.forEach { jobs.remove(it.id)?.cancel() }
        AssistantState.update { s -> s.copy(timers = s.timers.filterNot { t -> victims.any { it.id == t.id } }) }
        return victims.size
    }

    private fun fire(info: TimerInfo) {
        synchronized(this) {
            jobs.remove(info.id)
            AssistantState.update { it.copy(timers = it.timers.filterNot { t -> t.id == info.id }) }
        }
        val name = if (info.label.isBlank()) "timer" else "${info.label} timer"
        AssistantState.update {
            it.copy(
                alarmRinging = true,
                card = dev.frizz.tablet.net.UiCard("text", "Timer done", name.replaceFirstChar { c -> c.uppercase() } + " is finished"),
            )
        }
        sounds.startAlarm()
        sounds.speak("Your $name is done")
        alarmJob?.cancel()
        alarmJob = scope.launch { delay(60_000); dismissAlarm() }
    }

    fun dismissAlarm() {
        alarmJob?.cancel()
        sounds.stopAlarm()
        AssistantState.update { it.copy(alarmRinging = false) }
    }

    fun shutdown() { jobs.values.forEach { it.cancel() }; jobs.clear(); dismissAlarm() }
}
