package dev.frizz.tablet.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

/** Generated chimes (no asset files), alarm ringtone and Android TextToSpeech. */
class Sounds(private val ctx: Context) {
    companion object {
        /** Playback length of a chime (2 x 110 ms) plus start-up slack; the mic frames in this window are silenced. */
        const val CHIME_MS = 2 * 110L + 180L
    }

    private var ringtone: Ringtone? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private val pending = ArrayDeque<String>()
    @Volatile var speaking = false
        private set

    fun init() {
        if (tts != null) return
        tts = TextToSpeech(ctx.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
                tts?.setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) { speaking = true }
                    override fun onDone(utteranceId: String?) { speaking = false }
                    @Deprecated("deprecated") override fun onError(utteranceId: String?) { speaking = false }
                })
                ttsReady = true
                synchronized(pending) { while (pending.isNotEmpty()) speakNow(pending.removeFirst()) }
            } else Log.w("Sounds", "TTS init failed: $status")
        }
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        if (!ttsReady) { synchronized(pending) { pending.addLast(text) }; init(); return }
        speakNow(text)
    }

    private fun speakNow(text: String) {
        speaking = true
        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "frizz-${System.nanoTime()}")
    }

    fun stopSpeaking() { tts?.stop(); speaking = false }

    /** Short two-note chime. [up] = rising (wake/reminder), falling = session end. */
    fun chime(up: Boolean = true): Long {
        Thread {
            try {
                val rate = 24_000
                val notes = if (up) doubleArrayOf(784.0, 1175.0) else doubleArrayOf(1047.0, 698.0)
                val per = rate * 110 / 1000
                val pcm = ShortArray(per * notes.size)
                notes.forEachIndexed { n, f ->
                    for (i in 0 until per) {
                        val env = minOf(1.0, i / (rate * 0.008)) * (1.0 - i.toDouble() / per).coerceAtLeast(0.0)
                        pcm[n * per + i] = (sin(2 * PI * f * i / rate) * env * 0.5 * Short.MAX_VALUE).toInt().toShort()
                    }
                }
                val t = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC).build()
                t.write(pcm, 0, pcm.size)
                t.play()
                Thread.sleep(pcm.size * 1000L / rate + 80)
                t.release()
            } catch (e: Exception) { Log.w("Sounds", "chime failed", e) }
        }.start()
        return CHIME_MS
    }

    fun startAlarm() {
        if (ringtone?.isPlaying == true) return
        try {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ringtone = RingtoneManager.getRingtone(ctx, uri)?.apply {
                audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                isLooping = true
                play()
            }
        } catch (e: Exception) { Log.w("Sounds", "alarm failed", e) }
    }

    fun stopAlarm() { try { ringtone?.stop() } catch (_: Exception) {}; ringtone = null }

    fun release() {
        stopAlarm()
        tts?.shutdown(); tts = null; ttsReady = false
    }
}
