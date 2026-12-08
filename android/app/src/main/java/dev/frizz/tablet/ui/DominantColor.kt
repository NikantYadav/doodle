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

    /**
     * Calms a dominant colour for use as a faint background tone: saturation capped, brightness capped, and the
     * purple/violet/magenta/pink hues (about 250..340 degrees) are replaced by a neutral grey so the app never turns purple.
     * Input and output are 0xRRGGBB. Pure Kotlin.
     */
    fun subdue(rgb: Int): Int {
        val r = (rgb shr 16) and 0xFF; val g = (rgb shr 8) and 0xFF; val b = rgb and 0xFF
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
        val v = mx / 255.0
        val d = (mx - mn).toDouble()
        var h = if (d == 0.0) 0.0 else when (mx) {
            r -> ((g - b) / d) % 6
            g -> (b - r) / d + 2
            else -> (r - g) / d + 4
        } * 60
        if (h < 0) h += 360
        val sat = if (mx == 0) 0.0 else d / mx
        val purpleish = sat > 0.0 && h in 245.0..345.0
        val s2 = if (purpleish) 0.0 else min(sat, 0.45) * 0.6
        val v2 = min(v, 0.75)
        return hsvToRgb(h, s2, v2)
    }

    private fun hsvToRgb(h: Double, s: Double, v: Double): Int {
        val c = v * s
        val x = c * (1 - Math.abs((h / 60) % 2 - 1))
        val m = v - c
        val (r, g, b) = when {
            h < 60 -> Triple(c, x, 0.0); h < 120 -> Triple(x, c, 0.0); h < 180 -> Triple(0.0, c, x)
            h < 240 -> Triple(0.0, x, c); h < 300 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x)
        }
        fun f(t: Double) = ((t + m) * 255).toInt().coerceIn(0, 255)
        return (f(r) shl 16) or (f(g) shl 8) or f(b)
    }
}
