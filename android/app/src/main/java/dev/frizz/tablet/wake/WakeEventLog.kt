package dev.frizz.tablet.wake

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small ring-buffer event log of everything that happens to the wake listener (start, stop, death and why, restart,
 * silenced microphone ...). Kept in memory and mirrored to a file (survives a process kill, which is itself one of the
 * things worth seeing), shown on the wake diagnostics screen.
 */
class WakeEventLog(
    private val file: File? = null,
    private val maxLines: Int = 300,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private val lines = ArrayDeque<String>()
    @Volatile var version = 0
        private set

    init {
        try { file?.takeIf { it.exists() }?.readLines()?.takeLast(maxLines)?.let { lines.addAll(it) } } catch (_: Exception) {}
    }

    @Synchronized
    fun add(msg: String) {
        val line = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date(wallClock())) + "  " + msg
        lines.addLast(line)
        while (lines.size > maxLines) lines.removeFirst()
        version++
        try {
            file?.let { f ->
                f.parentFile?.mkdirs()
                // Rewrite compactly when the file grows well past the ring size, else append.
                if (f.length() > 64 * 1024) f.writeText(lines.joinToString("\n", postfix = "\n")) else f.appendText(line + "\n")
            }
        } catch (_: Exception) {}
    }

    @Synchronized fun snapshot(): List<String> = lines.toList()

    @Synchronized fun clear() { lines.clear(); version++; try { file?.delete() } catch (_: Exception) {} }

    companion object {
        /** Process-wide log; [WakeRuntime.init] points it at files/wake-events.log. */
        @Volatile var global = WakeEventLog()
            internal set
    }
}
