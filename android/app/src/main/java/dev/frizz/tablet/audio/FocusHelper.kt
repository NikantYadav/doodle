package dev.frizz.tablet.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * Audio focus for the length of a conversation: transient may-duck (Lower music) or transient (Pause music), so Spotify / a
 * video duck or pause while Frizz talks and get their volume back afterwards. Never holds focus outside a conversation,
 * except for [hold]: a short permanent focus after the user paused the music during the conversation, so that releasing
 * our transient focus does not make the player resume what the user just paused.
 */
class FocusHelper(ctx: Context) {
    private val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var req: AudioFocusRequest? = null

    private fun attrs() = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    private fun build(gain: Int) = AudioFocusRequest.Builder(gain)
        .setAudioAttributes(attrs())
        .setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener { }   // we keep talking whatever happens; nothing to react to
        .build()

    @Synchronized
    fun request(kind: FocusKind = FocusKind.MAY_DUCK) {
        if (kind == FocusKind.NONE) return
        val gain = if (kind == FocusKind.TRANSIENT) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        replace(gain)
    }

    /** Permanent focus: the previous holder gets a permanent loss and will not resume by itself. Released by [release]. */
    @Synchronized
    fun hold() = replace(AudioManager.AUDIOFOCUS_GAIN)

    private fun replace(gain: Int) {
        val old = req
        val r = build(gain)
        try { am.requestAudioFocus(r); req = r } catch (_: Exception) {}
        if (old != null && old !== r) try { am.abandonAudioFocusRequest(old) } catch (_: Exception) {}
    }

    @Synchronized
    fun release() {
        val r = req ?: return
        req = null
        try { am.abandonAudioFocusRequest(r) } catch (_: Exception) {}
    }
}
