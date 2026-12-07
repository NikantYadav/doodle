package dev.frizz.tablet.nowplaying

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * Platform adapter: listens to Android media sessions and feeds full snapshots to the [NowPlayingTracker].
 * Everything runs on its own looper thread (callbacks need a Handler; the service scope has no Looper). Every callback
 * rebuilds the snapshot from the controller's CURRENT metadata and playback state, so ordering between the two never matters.
 */
class MediaSessionWatcher(
    private val ctx: Context,
    private val tracker: NowPlayingTracker,
    private val onActivity: () -> Unit,
) {
    private class Entry(val id: String, val controller: MediaController) {
        lateinit var callback: MediaController.Callback
        var lastArt: Artwork? = null
        var lastBitmapRef: Bitmap? = null
        // What the callbacks delivered (so a callback never has to fetch a second full-size picture over binder).
        var md: MediaMetadata? = null
        var pb: PlaybackState? = null
        var remote = false
    }

    private val thread = HandlerThread("np-media").apply { start() }
    private val handler = Handler(thread.looper)
    private val entries = HashMap<String, Entry>()
    private var listening = false
    private val sm: MediaSessionManager? = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> reconcile(list.orEmpty()) }

    fun start() { handler.post { attach() } }

    /** Listener unbound/rebound, access toggled, app resumed: drop everything and attach again. */
    fun refresh() { handler.post { detach(); attach() } }

    /** Periodic safety net: re-read the session list and every snapshot. */
    fun resync() { handler.post { if (listening) reconcileNow() else attach() } }

    fun stop() {
        handler.post { detach(); tracker.reset() }
        thread.quitSafely()
    }

    private fun reconcileNow() {
        try { reconcile(sm?.getActiveSessions(NotificationAccess.component(ctx)).orEmpty()) } catch (e: SecurityException) { listening = false; detach() }
    }

    private fun attach() {
        val m = sm ?: return
        if (!NotificationAccess.isEnabled(ctx)) { tracker.syncSessions(emptySet()); return }
        try {
            if (!listening) {
                m.addOnActiveSessionsChangedListener(sessionsListener, NotificationAccess.component(ctx), handler)
                listening = true
            }
            reconcile(m.getActiveSessions(NotificationAccess.component(ctx)))
        } catch (e: SecurityException) {
            Log.w(TAG, "no media session access"); listening = false
            tracker.syncSessions(emptySet())
        } catch (e: Exception) { Log.w(TAG, "attach failed: ${e.javaClass.simpleName}") }
    }

    private fun detach() {
        try { sm?.removeOnActiveSessionsChangedListener(sessionsListener) } catch (_: Exception) {}
        listening = false
        for (e in entries.values) try { e.controller.unregisterCallback(e.callback) } catch (_: Exception) {}
        entries.clear()
    }

    private fun idOf(c: MediaController) = "${c.packageName}#${c.sessionToken.hashCode()}"

    private fun reconcile(list: List<MediaController>) {
        val ids = list.map { idOf(it) }.toSet()
        for (id in entries.keys.toList()) if (id !in ids) entries.remove(id)?.let { try { it.controller.unregisterCallback(it.callback) } catch (_: Exception) {} }
        for (c in list) {
            val id = idOf(c)
            val e = entries.getOrPut(id) {
                Entry(id, c).also { en ->
                    en.callback = object : MediaController.Callback() {
                        override fun onMetadataChanged(metadata: MediaMetadata?) { en.md = metadata; push(en) }
                        override fun onPlaybackStateChanged(state: PlaybackState?) { en.pb = state; push(en) }
                        override fun onAudioInfoChanged(info: MediaController.PlaybackInfo) { en.remote = info.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE; push(en) }
                        override fun onSessionDestroyed() {
                            entries.remove(en.id)
                            try { en.controller.unregisterCallback(this) } catch (_: Exception) {}
                            tracker.onSessionGone(en.id); onActivity()
                        }
                    }
                    try { c.registerCallback(en.callback, handler) } catch (_: Exception) {}
                    try { en.md = c.metadata } catch (_: Exception) {}       // once, at attach; later metadata comes from the callback
                }
            }
            try { e.pb = c.playbackState; e.remote = c.playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE } catch (_: Exception) {}
            push(e)
        }
        tracker.syncSessions(ids)
        onActivity()
    }

    private fun push(e: Entry) {
        try {
            val c = e.controller
            val md = e.md
            val pb = e.pb
            val art = try { artOf(e, md) } catch (_: Exception) { e.lastArt }
            val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            val snap = SessionSnapshot(
                sessionId = e.id, pkg = c.packageName.orEmpty(),
                mediaId = md?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
                title = title, artist = artist, album = md?.getString(MediaMetadata.METADATA_KEY_ALBUM),
                durationMs = md?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0) ?: 0L,
                art = art,
                state = stateOf(pb?.state ?: PlaybackState.STATE_NONE),
                positionMs = pb?.position ?: -1L,
                positionUpdatedAt = pb?.lastPositionUpdateTime ?: 0L,
                speed = pb?.playbackSpeed ?: 1f,
                remote = e.remote,
            )
            tracker.onSession(snap)
            onActivity()
        } catch (ex: Exception) { Log.w(TAG, "snapshot failed: ${ex.javaClass.simpleName}") }
    }

    private fun artOf(e: Entry, md: MediaMetadata?): Artwork? {
        md ?: return e.lastArt
        val bmp = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (bmp != null) {
            if (bmp === e.lastBitmapRef && e.lastArt != null) return e.lastArt
            val a = ArtworkFactory.fromBitmap(bmp, e.lastArt)
            e.lastBitmapRef = bmp; e.lastArt = a
            return a
        }
        val uri = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI) ?: md.getString(MediaMetadata.METADATA_KEY_ART_URI)
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
        if (!uri.isNullOrBlank() && (uri.startsWith("https://") || uri.startsWith("http://") || uri.startsWith("content://"))) {
            e.lastBitmapRef = null
            return ArtworkFactory.fromUri(uri).also { e.lastArt = it }
        }
        e.lastBitmapRef = null; e.lastArt = null
        return null
    }

    private fun stateOf(s: Int): PlayState = when (s) {
        PlaybackState.STATE_PLAYING, PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING -> PlayState.PLAYING
        PlaybackState.STATE_PAUSED -> PlayState.PAUSED
        PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING, PlaybackState.STATE_SKIPPING_TO_NEXT,
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS, PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> PlayState.BUFFERING
        PlaybackState.STATE_STOPPED -> PlayState.STOPPED
        else -> PlayState.NONE
    }

    private companion object { const val TAG = "MediaSessionWatcher" }
}
