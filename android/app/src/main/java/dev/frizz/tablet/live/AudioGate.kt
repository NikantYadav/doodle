package dev.frizz.tablet.live

/**
 * Sits between the microphone and the Live socket. The mic starts at the wake event, long before the socket is ready, so
 * everything the user says meanwhile is kept (max [maxBytes] = 10 s of 16 kHz PCM16, oldest dropped) and flushed IN ORDER
 * once a sender is attached (after `setupComplete`).
 *
 *  - [offer] is called on the capture thread; [attach]/[detach]/[serverContent] on the controller. One lock keeps the order.
 *  - A sender that returns false (socket congested or closed) keeps the chunk buffered; it is retried before newer audio.
 *  - Audio sent since attach is remembered until the first server content arrives. If the socket dies before that, [detach]
 *    puts it back at the head of the buffer, so a reconnect / key switch neither loses nor duplicates speech.
 *  - [mask] zeroes chunks captured while the wake chime plays, so the chime is never sent as speech (timing is kept).
 */
class AudioGate(
    private val maxBytes: Int = 320_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Chunk(val data: ByteArray)

    private val lock = Any()
    private val pending = ArrayDeque<Chunk>()
    private var pendingBytes = 0
    private val replay = ArrayDeque<Chunk>()
    private var replayBytes = 0
    private var sender: ((ByteArray, Int) -> Boolean)? = null
    private var maskUntil = 0L
    private var acked = false

    val bufferedBytes: Int get() = synchronized(lock) { pendingBytes }
    val isAttached: Boolean get() = synchronized(lock) { sender != null }

    /** Silence mic frames for the next [ms] milliseconds (the chime). */
    fun mask(ms: Long) { synchronized(lock) { maskUntil = maxOf(maskUntil, clock() + ms) } }

    /** Mic callback. [buf] may be reused by the caller, it is copied. */
    fun offer(buf: ByteArray, len: Int) {
        val data = buf.copyOf(len)
        synchronized(lock) {
            if (clock() < maskUntil) java.util.Arrays.fill(data, 0.toByte())
            pending.addLast(Chunk(data)); pendingBytes += len
            trim()
            if (sender != null) drain()
        }
    }

    /** Flushes everything buffered, then forwards live. */
    fun attach(send: (ByteArray, Int) -> Boolean) {
        synchronized(lock) { sender = send; acked = false; replay.clear(); replayBytes = 0; drain() }
    }

    /** Back to buffering (socket closed / reconnecting). Unacknowledged audio returns to the head of the buffer. */
    fun detach() {
        synchronized(lock) {
            sender = null
            if (!acked) {
                while (replay.isNotEmpty()) { val c = replay.removeLast(); pending.addFirst(c); pendingBytes += c.data.size }
            }
            replay.clear(); replayBytes = 0
            trim()
        }
    }

    /** The server answered: what we sent was received, no replay needed any more. */
    fun serverContent() { synchronized(lock) { acked = true; replay.clear(); replayBytes = 0 } }

    fun clear() { synchronized(lock) { pending.clear(); pendingBytes = 0; replay.clear(); replayBytes = 0; sender = null; acked = false } }

    private fun drain() {
        val s = sender ?: return
        while (pending.isNotEmpty()) {
            val c = pending.first()
            if (!s(c.data, c.data.size)) return
            pending.removeFirst(); pendingBytes -= c.data.size
            if (!acked) {
                replay.addLast(c); replayBytes += c.data.size
                while (replayBytes > maxBytes && replay.isNotEmpty()) replayBytes -= replay.removeFirst().data.size
            }
        }
    }

    private fun trim() {
        while (pendingBytes > maxBytes && pending.isNotEmpty()) pendingBytes -= pending.removeFirst().data.size
    }
}
