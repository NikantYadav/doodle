package dev.frizz.tablet.nowplaying

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat

/**
 * Notification access is only the key that lets Android hand us the media sessions (MediaSessionManager checks it).
 * Frizz never reads, stores or sends a notification: [NowPlayingListenerService] has no notification callbacks at all.
 */
object NotificationAccess {
    fun component(ctx: Context) = ComponentName(ctx, NowPlayingListenerService::class.java)

    fun isEnabled(ctx: Context): Boolean = try {
        NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
    } catch (_: Exception) { false }

    /** Asks Android to bind the listener again (it was unbound by the system or the user toggled it). */
    fun requestRebind(ctx: Context) {
        try { NotificationListenerService.requestRebind(component(ctx)) } catch (_: Exception) {}
    }

    /** Opens Frizz's own entry of the notification access page when Android 11+ has one, else the list. */
    fun open(ctx: Context) {
        val tries = ArrayList<Intent>()
        if (Build.VERSION.SDK_INT >= 30)
            tries += Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component(ctx).flattenToString())
        tries += Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        tries += Intent(Settings.ACTION_SETTINGS)
        for (i in tries) {
            try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
        }
    }

    // The access prompt on the now-playing card is shown until it was used or dismissed once.
    private const val PREFS = "frizz_nowplaying"
    fun promptDone(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("promptDone", false)
    fun markPromptDone(ctx: Context) { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("promptDone", true).apply() }
}
