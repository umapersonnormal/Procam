package com.ultracamera.imaging

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Sharpening with halo and noise control. */
object Sharpen {
    /**
     * Unsharp mask on luma. [threshold] (8-bit units) suppresses sharpening of noise-level
     * differences; overshoot is limited to the local min/max to avoid halos.
     */
    fun unsharpLuma(img: YuvFrame, radius: Float, amount: Float, threshold: Float, mask: ByteArray? = null) {
        if (amount <= 0f) return
        val w = img.width
        val h = img.height
        val src = FloatPlane.fromBytes(w, h, img.y, 1f)
        val blur = Filters.gaussianBlur(src, radius)
        Parallel.forRows(h) { y ->
            for (x in 0 until w) {
                val i = y * w + x
                val c = src.data[i]
                val d = c - blur.data[i]
                val ad = abs(d)
                if (ad <= threshold) continue
                val soft = (ad - threshold) / ad // soft threshold
                var a = amount
                if (mask != null) a *= mask[i].u8() / 255f
                var v = c + a * d * soft
                // Halo limit: clamp to neighbourhood extremes +- small margin.
                var lo = c
                var hi = c
                if (x in 1 until w - 1 && y in 1 until h - 1) {
                    val l = src.data[i - 1]; val r = src.data[i + 1]; val t = src.data[i - w]; val b = src.data[i + w]
                    lo = min(min(min(l, r), min(t, b)), c); hi = max(max(max(l, r), max(t, b)), c)
                }
                if (v < lo - 6f) v = lo - 6f
                if (v > hi + 6f) v = hi + 6f
                img.y[i] = clampByte(v)
            }
        }
    }

    /** Large-radius, low-amount local contrast ("clarity"), masked away from deep shadows/highlights. */
    fun localContrast(img: YuvFrame, radius: Float, amount: Float, mask: ByteArray? = null) {
        if (amount <= 0f) return
        val w = img.width
        val h = img.height
        val src = FloatPlane.fromBytes(w, h, img.y, 1f)
        // Approximate a large Gaussian with three box passes on a 1/4 downsample for speed.
        val small = Filters.downsampleBytes(img.y, w, h, 4)
        var b = small
        val r = max(1, (radius / 4f).toInt())
        repeat(3) { b = Filters.boxBlur(b, r) }
        Parallel.forRows(h) { y ->
            val fy = (y + 0.5f) / 4f - 0.5f
            for (x in 0 until w) {
                val i = y * w + x
                val base = b.sample((x + 0.5f) / 4f - 0.5f, fy) * 255f
                val c = src.data[i]
                var a = amount * midtoneWeight(c)
                if (mask != null) a *= mask[i].u8() / 255f
                img.y[i] = clampByte(c + a * (c - base))
            }
        }
    }

    private fun midtoneWeight(v: Float): Float {
        val t = (v - 128f) / 128f
        return max(0f, 1f - t * t)
    }
}

/** Edge-preserving noise reduction tuned to measured noise. */
object Denoise {

    /**
     * Luma: 5x5 bilateral-style filter with range sigma tied to noise level. [strength] 0..1
     * scales the effect; details well above noise are untouched.
     */
    fun luma(img: YuvFrame, noiseSigma: Float, strength: Float, mask: ByteArray? = null) {
        if (strength <= 0f || noiseSigma < 0.6f) return
        val w = img.width
        val h = img.height
        val src = img.y.copyOf()
        val sr = max(1f, noiseSigma * 2.2f)
        val inv2r = 1f / (2f * sr * sr)
        val spatial = FloatArray(25)
        var k = 0
        for (j in -2..2) for (i in -2..2) spatial[k++] = exp(-(i * i + j * j) / (2f * 1.4f * 1.4f))
        val rangeLut = FloatArray(256) { exp(-(it * it) * inv2r) }
        Parallel.forRows(h) { y ->
            if (y < 2 || y >= h - 2) return@forRows
            for (x in 2 until w - 2) {
                val i = y * w + x
                val c = src[i].u8()
                var acc = 0f
                var ws = 0f
                var kk = 0
                for (j in -2..2) {
                    val row = i + j * w
                    for (ii in -2..2) {
                        val v = src[row + ii].u8()
                        val wt = spatial[kk++] * rangeLut[abs(v - c)]
                        acc += v * wt
                        ws += wt
                    }
                }
                var s = strength
                if (mask != null) s *= mask[i].u8() / 255f
                val f = acc / ws
                img.y[i] = clampByte(c + (f - c) * s)
            }
        }
    }

    /**
     * Chroma: joint (cross) bilateral on the half-resolution chroma planes guided by luma, which
     * removes colour blotches without bleeding colour across luminance edges.
     */
    fun chroma(img: YuvFrame, noiseSigma: Float, strength: Float, radius: Int = 3) {
        if (strength <= 0f) return
        val cw = img.cw
        val ch = img.ch
        val w = img.width
        val uSrc = img.u.copyOf()
        val vSrc = img.v.copyOf()
        // Luma guide at chroma resolution.
        val guide = ByteArray(cw * ch)
        for (y in 0 until ch) for (x in 0 until cw) {
            val i = 2 * y * w + 2 * x
            guide[y * cw + x] = ((img.y[i].u8() + img.y[i + 1].u8() + img.y[i + w].u8() + img.y[i + w + 1].u8()) / 4).toByte()
        }
        val sl = max(2f, noiseSigma * 2.5f)
        val sc = max(2f, noiseSigma * 3.5f)
        val lumLut = FloatArray(256) { exp(-(it * it) / (2f * sl * sl)) }
        val chrLut = FloatArray(512) { exp(-(it * it) / (2f * sc * sc)) }
        Parallel.forRows(ch) { y ->
            for (x in 0 until cw) {
                val i = y * cw + x
                val g = guide[i].u8()
                val cu = uSrc[i].u8()
                val cv = vSrc[i].u8()
                var au = 0f
                var av = 0f
                var ws = 0f
                var j = -radius
                while (j <= radius) {
                    val yy = min(ch - 1, max(0, y + j))
                    var ii = -radius
                    while (ii <= radius) {
                        val xx = min(cw - 1, max(0, x + ii))
                        val n = yy * cw + xx
                        val u = uSrc[n].u8()
                        val v = vSrc[n].u8()
                        val wt = lumLut[abs(guide[n].u8() - g)] * chrLut[min(511, abs(u - cu) + abs(v - cv))]
                        au += u * wt; av += v * wt; ws += wt
                        ii++
                    }
                    j++
                }
                img.u[i] = clampByte(cu + (au / ws - cu) * strength)
                img.v[i] = clampByte(cv + (av / ws - cv) * strength)
            }
        }
    }

    /** Removes isolated hot/stuck pixels (long exposures / astro). */
    fun hotPixels(img: YuvFrame, threshold: Int = 40) {
        val w = img.width
        val h = img.height
        val src = img.y.copyOf()
        Parallel.forRows(h) { y ->
            if (y < 1 || y >= h - 1) return@forRows
            for (x in 1 until w - 1) {
                val i = y * w + x
                val c = src[i].u8()
                var mx = 0
                var sum = 0
                for (j in -1..1) for (k in -1..1) {
                    if (j == 0 && k == 0) continue
                    val v = src[i + j * w + k].u8()
                    if (v > mx) mx = v
                    sum += v
                }
                if (c > mx + threshold) img.y[i] = (sum / 8).toByte()
            }
        }
    }
}
