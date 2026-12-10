package com.ultracamera.imaging

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Image statistics used for metering decisions and adaptive processing. */
object Stats {

    /** 256-bin histogram of an 8-bit plane (optionally subsampled by [step]). */
    fun histogram(plane: ByteArray, w: Int, h: Int, step: Int = 1): IntArray {
        val hist = IntArray(256)
        var y = 0
        while (y < h) {
            var i = y * w
            val end = i + w
            while (i < end) {
                hist[plane[i].u8()]++
                i += step
            }
            y += step
        }
        return hist
    }

    fun mean(hist: IntArray): Float {
        var s = 0L
        var n = 0L
        for (i in hist.indices) { s += i.toLong() * hist[i]; n += hist[i] }
        return if (n == 0L) 0f else s.toFloat() / n
    }

    /** Value below which [fraction] of pixels fall. */
    fun percentile(hist: IntArray, fraction: Float): Int {
        val total = hist.sum().toLong()
        val target = (total * fraction).toLong()
        var acc = 0L
        for (i in hist.indices) {
            acc += hist[i]
            if (acc >= target) return i
        }
        return 255
    }

    fun clippedFractionHigh(hist: IntArray, threshold: Int = 250): Float {
        val total = hist.sum().toFloat()
        if (total == 0f) return 0f
        var c = 0
        for (i in threshold..255) c += hist[i]
        return c / total
    }

    fun clippedFractionLow(hist: IntArray, threshold: Int = 5): Float {
        val total = hist.sum().toFloat()
        if (total == 0f) return 0f
        var c = 0
        for (i in 0..threshold) c += hist[i]
        return c / total
    }

    /**
     * Estimates the standard deviation of additive noise of an 8-bit plane, in 8-bit units,
     * using the median absolute deviation of a Laplacian-like high-pass (Immerkaer's method
     * variant). Robust to image content.
     */
    fun estimateNoiseSigma(plane: ByteArray, w: Int, h: Int, step: Int = 2): Float {
        val hist = IntArray(1024)
        var n = 0
        var y = 1
        while (y < h - 1) {
            var x = 1
            while (x < w - 1) {
                val i = y * w + x
                val c = plane[i].u8()
                // Skip near-clipped pixels which carry no noise information.
                if (c in 4..251) {
                    val l = 4 * c - plane[i - 1].u8() - plane[i + 1].u8() - plane[i - w].u8() - plane[i + w].u8()
                    val a = abs(l).coerceAtMost(1023)
                    hist[a]++
                    n++
                }
                x += step
            }
            y += step
        }
        if (n == 0) return 1f
        var acc = 0
        var med = 0
        for (i in hist.indices) {
            acc += hist[i]
            if (acc >= n / 2) { med = i; break }
        }
        // For Gaussian noise: Laplacian std = sigma*sqrt(20); MAD -> sigma = 1.4826*MAD.
        return max(0.5f, 1.4826f * med / sqrt(20f))
    }

    /**
     * Builds a LUT that maps the tone distribution of [src] onto [ref] (histogram matching).
     * Used to align differently exposed frames.
     */
    fun histogramMatchLut(src: IntArray, ref: IntArray): IntArray {
        val cs = cumulative(src)
        val cr = cumulative(ref)
        val lut = IntArray(256)
        var j = 0
        for (i in 0 until 256) {
            while (j < 255 && cr[j] < cs[i]) j++
            lut[i] = j
        }
        return lut
    }

    private fun cumulative(h: IntArray): FloatArray {
        val total = max(1L, h.sum().toLong()).toFloat()
        val c = FloatArray(256)
        var acc = 0L
        for (i in 0 until 256) { acc += h[i]; c[i] = acc / total }
        return c
    }

    /** Sharpness score (variance of Laplacian) on a subsampled plane; used to pick the sharpest burst frame. */
    fun sharpness(plane: ByteArray, w: Int, h: Int, step: Int = 3): Double {
        var sum = 0.0
        var sum2 = 0.0
        var n = 0
        var y = 1
        while (y < h - 1) {
            var x = 1
            while (x < w - 1) {
                val i = y * w + x
                val l = (4 * plane[i].u8() - plane[i - 1].u8() - plane[i + 1].u8() - plane[i - w].u8() - plane[i + w].u8()).toDouble()
                sum += l; sum2 += l * l; n++
                x += step
            }
            y += step
        }
        if (n == 0) return 0.0
        val m = sum / n
        return sum2 / n - m * m
    }
}
