package dev.frizz.tablet.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.frizz.tablet.R
import dev.frizz.tablet.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Foreground (microphone) service that keeps the assistant alive: wake word, sessions, reminders. */
class AssistantService : Service() {
    companion object {
        private const val TAG = "AssistantService"
        const val ACTION_START = "dev.frizz.tablet.START"
        const val ACTION_RELOAD = "dev.frizz.tablet.RELOAD"
        const val ACTION_TAP = "dev.frizz.tablet.TAP"
        const val ACTION_STOP_SESSION = "dev.frizz.tablet.STOP_SESSION"
        const val ACTION_DISMISS_ALARM = "dev.frizz.tablet.DISMISS_ALARM"
        const val ACTION_QUIT = "dev.frizz.tablet.QUIT"
        const val EXTRA_FROM_UI = "from_ui"
        private const val CHANNEL = "frizz_assistant"
        private const val NOTIF_ID = 1

        fun start(ctx: Context, action: String = ACTION_START, fromUi: Boolean = false) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            val i = Intent(ctx, AssistantService::class.java).setAction(action).putExtra(EXTRA_FROM_UI, fromUi)
            try {
                ContextCompat.startForegroundService(ctx, i)
            } catch (e: Exception) {
                Log.w(TAG, "cannot start service: ${e.message}")
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var controller: AssistantController? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Frizz assistant", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Keeps Frizz listening for the wake word"
                    setShowBadge(false)
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Microphone-type FGS requires RECORD_AUDIO on Android 11+ (otherwise SecurityException).
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO not granted; not starting")
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(NOTIF_ID, n)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            stopSelf(); return START_NOT_STICKY
        }
        acquireLocks()
        val c = controller ?: AssistantController(applicationContext, scope).also {
            controller = it
            it.start()
        }
        when (intent?.action) {
            ACTION_RELOAD -> c.ensure(fromUi = true, reload = true)
            ACTION_TAP -> c.tapToTalk()
            ACTION_STOP_SESSION -> c.requestStop()
            ACTION_DISMISS_ALARM -> c.dismissAlarm()
            ACTION_QUIT -> { stopSelf(); return START_NOT_STICKY }
            else -> c.ensure(fromUi = intent?.getBooleanExtra(EXTRA_FROM_UI, false) == true, reload = false)
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val talk = PendingIntent.getService(
            this, 1, Intent(this, AssistantService::class.java).setAction(ACTION_TAP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_frizz)
            .setContentTitle("Frizz is listening")
            .setContentText("Say the wake word or tap to talk")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Talk", talk)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "frizz:assistant").apply {
                setReferenceCounted(false); acquire()
            }
        }
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "frizz:wifi").apply {
                setReferenceCounted(false); acquire()
            }
        }
    }

    private fun stopForegroundCompat() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        controller?.shutdown(); controller = null
        scope.cancel()
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wakeLock = null; wifiLock = null
        super.onDestroy()
    }
}
