package dev.frizz.tablet.tools

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.provider.Settings
import dev.frizz.tablet.service.AssistantState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Executes the tools whose target is "device" (see CONTRACT.md). */
class DeviceTools(private val ctx: Context, private val timers: TimerManager) {

    suspend fun execute(name: String, args: JsonObject): ToolOutcome = try {
        when (name) {
            "set_timer" -> setTimer(args)
            "cancel_timer" -> cancelTimer(args)
            "set_volume" -> setVolume(args)
            "set_brightness" -> setBrightness(args)
            "open_app" -> openApp(args)
            "stop_listening" -> ToolOutcome(ok { put("stopped", true) }, endSession = true)
            "get_device_status" -> status()
            else -> ToolOutcome(fail("Unknown device tool: $name"))
        }
    } catch (e: Exception) {
        ToolOutcome(fail(e.message ?: e.javaClass.simpleName))
    }

    private fun num(args: JsonObject, key: String): Double? =
        (args[key] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }

    private fun setTimer(args: JsonObject): ToolOutcome {
        val secs = num(args, "seconds")?.toInt() ?: return ToolOutcome(fail("seconds is required"))
        if (secs <= 0 || secs > 24 * 3600) return ToolOutcome(fail("seconds must be between 1 and 86400"))
        val label = args["label"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val t = timers.start(secs, label)
        return ToolOutcome(ok { put("seconds", secs); put("label", label); put("ends_at", t.endAtMs) })
    }

    private fun cancelTimer(args: JsonObject): ToolOutcome {
        val n = timers.cancel(args["label"]?.jsonPrimitive?.contentOrNull)
        timers.dismissAlarm()
        return ToolOutcome(ok { put("cancelled", n) })
    }

    private fun audio() = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun setVolume(args: JsonObject): ToolOutcome {
        val level = (num(args, "level") ?: return ToolOutcome(fail("level is required"))).toInt().coerceIn(0, 100)
        val am = audio()
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val idx = Math.round(level / 100f * max)
        dev.frizz.tablet.audio.DuckBus.onToolVolume?.invoke(idx)   // a running conversation must not restore over this
        am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0)
        return ToolOutcome(ok { put("level", level) })
    }

    private fun setBrightness(args: JsonObject): ToolOutcome {
        val level = (num(args, "level") ?: return ToolOutcome(fail("level is required"))).toInt().coerceIn(0, 100)
        if (Settings.System.canWrite(ctx)) {
            val cr = ctx.contentResolver
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, maxOf(1, Math.round(level * 2.55f)))
            AssistantState.update { it.copy(windowBrightness = null) }
            return ToolOutcome(ok { put("level", level); put("applied", "system") })
        }
        AssistantState.update {
            it.copy(
                windowBrightness = maxOf(0.01f, level / 100f),
                status = "Grant 'Modify system settings' to Frizz (Settings, gear icon) for full brightness control",
            )
        }
        return ToolOutcome(ok {
            put("level", level); put("applied", "app_window")
            put("note", "Modify-system-settings permission not granted; only this app's window brightness changed")
        }, ui = dev.frizz.tablet.net.UiCard("text", "Brightness", "Grant 'Modify system settings' in Frizz settings for full control"))
    }

    private fun openApp(args: JsonObject): ToolOutcome {
        val query = args["name"]?.jsonPrimitive?.contentOrNull ?: return ToolOutcome(fail("name is required"))
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0).map {
            AppMatcher.Candidate(it.loadLabel(pm).toString(), it.activityInfo.packageName)
        }.distinctBy { it.packageName }
        val match = AppMatcher.bestMatch(query, apps) ?: return ToolOutcome(fail("No installed app matches '$query'"))
        val intent = pm.getLaunchIntentForPackage(match.packageName)
            ?: return ToolOutcome(fail("Cannot launch ${match.label}"))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        ctx.startActivity(intent)
        return ToolOutcome(ok { put("app", match.label); put("package", match.packageName) })
    }

    private fun status(): ToolOutcome {
        val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val st = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        @Suppress("DEPRECATION")
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val info = try { wifi.connectionInfo } catch (_: Exception) { null }
        val connected = info != null && info.networkId != -1
        val am = audio()
        val vol = Math.round(am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        return ToolOutcome(ok {
            put("battery_percent", if (level >= 0) level * 100 / scale else -1)
            put("charging", charging)
            put("wifi_connected", connected)
            if (connected) {
                put("wifi_ssid", info?.ssid?.trim('"') ?: "")
                put("wifi_rssi_dbm", info?.rssi ?: 0)
            }
            put("volume_percent", vol)
            put("active_timers", AssistantState.state.value.timers.size)
        })
    }

    private inline fun ok(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject { put("ok", true); block() }

    private fun fail(msg: String): JsonObject = errorJson(msg)
}
