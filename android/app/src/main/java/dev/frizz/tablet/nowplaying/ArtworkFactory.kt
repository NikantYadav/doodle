package dev.frizz.tablet.nowplaying

import android.graphics.Bitmap
import dev.frizz.tablet.ui.DominantColor

/** Builds [Artwork] from a session's bitmap: identity hash, a copy limited to 480 px (2 GB device) and the tint of that very picture. */
object ArtworkFactory {
    private const val MAX_PX = 480

    /** Cheap content identity: size plus 64 sampled pixels (a re-delivered copy of the same picture gets the same id). */
    fun idOf(b: Bitmap): String {
        var h = 1125899906842597L
        val w = b.width; val hh = b.height
        if (w <= 0 || hh <= 0) return "bmp:empty"
        for (yi in 0 until 8) for (xi in 0 until 8) {
            val px = b.getPixel(((xi * 2 + 1) * w / 16).coerceIn(0, w - 1), ((yi * 2 + 1) * hh / 16).coerceIn(0, hh - 1))
            h = 31 * h + px
        }
        return "bmp:${w}x$hh:${java.lang.Long.toHexString(h)}"
    }

    fun fromBitmap(b: Bitmap, previous: Artwork?): Artwork? {
        if (b.isRecycled || b.width <= 0 || b.height <= 0) return null
        val id = idOf(b)
        if (previous != null && previous.id == id) return previous
        val scale = MAX_PX.toFloat() / maxOf(b.width, b.height)
        val copy = if (scale < 1f) Bitmap.createScaledBitmap(b, (b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1), true)
        else b.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        return Artwork(id, copy, tintOf(copy))
    }

    fun fromUri(uri: String): Artwork = Artwork("uri:$uri", uri, null)

    private fun tintOf(b: Bitmap): Int? = try {
        val s = Bitmap.createScaledBitmap(b, 48, 48, true)
        val px = IntArray(48 * 48)
        s.getPixels(px, 0, 48, 0, 0, 48, 48)
        if (s !== b) s.recycle()
        DominantColor.fromPixels(px)?.let { DominantColor.subdue(it) }?.let { 0xFF000000.toInt() or it }
    } catch (_: Exception) { null }
}
