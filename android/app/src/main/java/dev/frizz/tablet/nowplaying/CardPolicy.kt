package dev.frizz.tablet.nowplaying

import dev.frizz.tablet.net.UiCard

/**
 * The hub's now_playing card is only a placeholder: the media session wins whenever it has data. A card that arrives while
 * a session is known is ignored (it must never overwrite newer session data), one that arrives first is dropped as soon as
 * session data shows up (and never comes back), and without any session it expires after [TTL_MS] instead of going stale.
 */
class HubPlaceholder(private val clock: () -> Long) {
    companion object { const val TTL_MS = 5 * 60_000L }

    private var card: UiCard? = null
    private var arrivedAt = 0L
    private var consumed = false

    fun onCard(c: UiCard, liveExists: Boolean) { card = c; arrivedAt = clock(); consumed = liveExists }
    fun clear() { card = null; consumed = false }

    /** The placeholder card to show now, or null. */
    fun visible(liveExists: Boolean): UiCard? {
        if (liveExists) { consumed = true; return null }
        val c = card ?: return null
        if (consumed) return null
        if (clock() - arrivedAt >= TTL_MS) { card = null; return null }
        return c
    }

    fun deadline(): Long? = if (card != null && !consumed) arrivedAt + TTL_MS else null
}

object NowPlayingCards {
    /** The card the home screen shows for a live track. The picture travels WITH the card (np-art:<id>), so title and art always pair. */
    fun liveCard(d: NowPlayingData): UiCard = UiCard(
        type = "now_playing", title = d.track.title, subtitle = d.track.artist,
        image = ArtRegistry.refFor(d.track.art), items = listOf("np:" + d.track.key),
    )

    fun isLive(card: UiCard?) = card != null && card.type == "now_playing" && card.items.firstOrNull()?.startsWith("np:") == true
}
