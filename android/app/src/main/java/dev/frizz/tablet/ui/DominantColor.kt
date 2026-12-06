package dev.frizz.tablet.ui

import kotlin.math.max
import kotlin.math.min

/** Picks a vivid dominant colour from ARGB pixels (hue histogram weighted by saturation and brightness). Pure Kotlin. */
object DominantColor {
    /** Returns 0xRRGGBB (alpha stripped) or null when the image is basically grey/black/white. */
    fun fromPixels(px: IntArray): Int? {
        if (px.isEmpty()) return null
        val buckets = 12
        val w = DoubleArray(buckets); val r = DoubleArray(buckets); val g = DoubleArray(buckets); val b = DoubleArray(buckets)
        for (p in px) {
            if ((p ushr 24) < 128) continue
            val rr = (p shr 16) and 0xFF; val gg = (p shr 8) and 0xFF; val bb = p and 0xFF
            val mx = max(rr, max(gg, bb)); val mn = min(rr, min(gg, bb))
            if (mx == 0) continue
            val v = mx / 255.0; val s = (mx - mn).toDouble() / mx
            if (s < 0.18 || v < 0.2) continue
            val d = (mx - mn).toDouble()
            var h = when (mx) {
                rr -> ((gg - bb) / d) % 6
                gg -> (bb - rr) / d + 2
                else -> (rr - gg) / d + 4
            } * 60
            if (h < 0) h += 360
            val k = min(buckets - 1, (h / (360.0 / buckets)).toInt())
            val wt = s * s * v
            w[k] += wt; r[k] += rr * wt; g[k] += gg * wt; b[k] += bb * wt
        }
        var best = -1
        for (i in 0 until buckets) if (w[i] > 0 && (best < 0 || w[i] > w[best])) best = i
        if (best < 0 || w[best] < px.size * 0.004) return null
        return ((r[best] / w[best]).toInt() shl 16) or ((g[best] / w[best]).toInt() shl 8) or (b[best] / w[best]).toInt()
    }
}
