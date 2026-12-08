package dev.frizz.tablet.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface LiveListener {
    /** Called on the OkHttp reader thread for every parsed frame after setupComplete. */
    fun onServerMessage(msg: ServerMessage)

    /** Called once when the socket closes or fails. [error] is null for a clean close. */
    fun onClosed(code: Int, reason: String, error: Throwable?)
}

/** [code] = HTTP status or WebSocket close code when known (0 otherwise). */
class LiveException(message: String, val code: Int = 0) : IOException(message)

/**
 * One Gemini Live WebSocket. Handles text AND binary frames (the server may send JSON in binary frames).
 * Usage: connect() (suspends until setupComplete) -> sendAudio()/sendToolResponse() -> close().
 */
class LiveSession(http: OkHttpClient) {
    private val client = http.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    private val closed = AtomicBoolean(false)
    @Volatile private var setupDone = false

    /** SystemClock.elapsedRealtime() when the socket opened / setupComplete arrived (0 = not yet); for the timing log. */
    @Volatile var openedAt = 0L
        private set
    @Volatile var setupAt = 0L
        private set

    val isOpen: Boolean get() = socket != null && !closed.get() && setupDone

    suspend fun connect(wsUrl: String, setup: JsonObject, listener: LiveListener, timeoutMs: Long = 12_000) {
        val ready = CompletableDeferred<Unit>()
        val req = Request.Builder().url(wsUrl).build()
        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openedAt = android.os.SystemClock.elapsedRealtime()
                webSocket.send(LiveMessages.buildSetup(setup))
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

            // Gemini Live frequently delivers JSON as binary frames.
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())

            private fun handle(raw: String) {
                val m = LiveMessages.parseServerMessage(raw)
                if (m.error != null && !setupDone) {
                    // an {"error":...} frame before setup is fatal (quota / bad key); unparseable frames are ignored
                    if (m.error.startsWith(LiveMessages.SERVER_ERROR_PREFIX))
                        ready.completeExceptionally(LiveException(m.error))
                    return
                }
                if (m.setupComplete && !setupDone) {
                    setupDone = true
                    setupAt = android.os.SystemClock.elapsedRealtime()
                    ready.complete(Unit)
                }
                if (setupDone) listener.onServerMessage(m)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(code, reason, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = try { response?.body?.string()?.take(300) } catch (_: Exception) { null }
                val msg = buildString {
                    append(t.message ?: t.javaClass.simpleName)
                    if (response != null) append(" (HTTP ${response.code})")
                    if (!detail.isNullOrBlank()) append(": $detail")
                }
                finish(response?.code ?: 0, msg, LiveException(msg, response?.code ?: 0))
            }

            private fun finish(code: Int, reason: String, err: Throwable?) {
                if (!closed.compareAndSet(false, true)) return
                if (!ready.isCompleted) {
                    ready.completeExceptionally(err ?: LiveException("Closed before setup complete ($code $reason)", code))
                } else {
                    listener.onClosed(code, reason, err)
                }
            }
        })
        socket = ws
        try {
            withTimeout(timeoutMs) { ready.await() }
        } catch (e: TimeoutCancellationException) {
            close()
            throw LiveException("Timed out waiting for Gemini setupComplete")
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    /** Returns false if the frame was dropped (closed or send buffer congested). */
    fun sendAudio(pcm: ByteArray, length: Int = pcm.size): Boolean {
        val ws = socket ?: return false
        if (!isOpen || ws.queueSize() > 512 * 1024) return false
        return ws.send(LiveMessages.buildAudioChunk(pcm, length))
    }

    /** Text typed / tapped by the user, as realtimeInput.text (same stream as the audio, does not interrupt generation). */
    fun sendText(text: String): Boolean = socket?.send(LiveMessages.buildText(text)) ?: false

    fun sendAudioStreamEnd() { socket?.send(LiveMessages.buildAudioStreamEnd()) }

    fun sendToolResponse(responses: List<FunctionResponse>): Boolean =
        socket?.send(LiveMessages.buildToolResponse(responses)) ?: false

    fun close() {
        val ws = socket ?: return
        if (closed.compareAndSet(false, true)) {
            ws.close(1000, "bye")
        } else {
            ws.cancel()
        }
        socket = null
    }
}
