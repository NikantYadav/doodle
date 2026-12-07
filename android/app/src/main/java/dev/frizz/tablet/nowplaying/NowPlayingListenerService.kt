package dev.frizz.tablet.nowplaying

import android.service.notification.NotificationListenerService

/**
 * Exists ONLY so Android lets the app list media sessions (MediaSessionManager.getActiveSessions needs an enabled
 * notification listener). It deliberately overrides no notification callback: it never sees, reads, stores or sends a notification.
 */
class NowPlayingListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        NowPlayingBus.listenerEvents.tryEmit(true)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        NowPlayingBus.listenerEvents.tryEmit(false)
        if (NotificationAccess.isEnabled(this)) NotificationAccess.requestRebind(this)
    }
}
