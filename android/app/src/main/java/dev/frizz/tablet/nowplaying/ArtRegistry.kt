package dev.frizz.tablet.nowplaying

import android.graphics.Bitmap

/**
 * The few album pictures the UI may still need (the card that is fading out, the one fading in, the lyrics screen).
 * Cards carry "np-art:<id>" instead of a URL so the picture shown is always the one that came with that title.
 */
object ArtRegistry {
    const val PREFIX = "np-art:"
    private const val MAX = 4
    private val map = object : LinkedHashMap<String, Artwork>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Artwork>?) = size > MAX
    }

    fun isLocal(ref: String?) = ref != null && ref.startsWith(PREFIX)

    /** The reference to put into a card for [art]: a plain URL when the player gave a URL, else a registry id. */
    @Synchronized
    fun refFor(art: Artwork?): String? {
        art ?: return null
        val h = art.handle
        if (h is String) return h
        if (h is Bitmap) { map[art.id] = art; return PREFIX + art.id }
        return null
    }

    @Synchronized fun bitmap(ref: String?): Bitmap? = if (isLocal(ref)) map[ref!!.removePrefix(PREFIX)]?.handle as? Bitmap else null
    @Synchronized fun tint(ref: String?): Int? = if (isLocal(ref)) map[ref!!.removePrefix(PREFIX)]?.tint else null
    @Synchronized fun clear() { map.clear() }
}
