package com.ultracamera.imaging

import kotlin.math.max
import kotlin.math.min

/**
 * Portrait background blur driven by a subject mask (e.g. from an on-device segmentation model).
 * Uses mask-normalized blurring so the subject's colours never bleed into the background, and a
 * feathered composite to keep hair/edges natural.
 */
object Bokeh {

    /**
     * @param mask subject probability 0..1, any resolution (resampled internally).
     * @param strength 0..1 blur strength (maps to blur radius relative to image size).
     */
    fun render(img: YuvFrame, mask: FloatPlane, strength: Float): YuvFrame {
        if (strength <= 0f) return img
        val w = img.width
        val h = img.height
        val f = 4
        val sw = w / f
        val sh = h / f
        val m = Filters.resizeBilinear(mask, sw, sh)
        // Slightly erode the subject mask so the background blur never includes subject pixels.
        val bgW = FloatPlane(sw, sh)
        for (i in bgW.data.indices) bgW.data[i] = (1f - m.data[i]).let { it * it }
        val radius = max(2, (min(sw, sh) * 0.012f * (0.4f + strength * 1.6f)).toInt())
        fun blurPlane(p: FloatPlane): FloatPlane {
            val pre = FloatPlane(p.width, p.height)
            for (i in pre.data.indices) pre.data[i] = p.data[i] * bgW.data[i]
            var a = pre
            var b = bgW
            repeat(3) { a = Filters.boxBlur(a, radius); b = Filters.boxBlur(b, radius) }
            val out = FloatPlane(p.width, p.height)
            for (i in out.data.indices) out.data[i] = if (b.data[i] > 1e-3f) a.data[i] / b.data[i] else p.data[i]
            return out
        }
        val ySmall = Filters.downsampleBytes(img.y, w, h, f).also { for (i in it.data.indices) it.data[i] *= 255f }
        val uSmall = Filters.downsampleBytes(img.u, img.cw, img.ch, f / 2).also { for (i in it.data.indices) it.data[i] *= 255f }
        val vSmall = Filters.downsampleBytes(img.v, img.cw, img.ch, f / 2).also { for (i in it.data.indices) it.data[i] *= 255f }
        val yb = blurPlane(ySmall)
        val ub = blurPlane(uSmall)
        val vb = blurPlane(vSmall)
        // Feathered full-res mask.
        val fm = Filters.gaussianBlur(m, 1.2f)
        val out = img.copy()
        Parallel.forRows(h) { y ->
            val fy = (y + 0.5f) / f - 0.5f
            for (x in 0 until w) {
                val fx = (x + 0.5f) / f - 0.5f
                val a = fm.sample(fx, fy).coerceIn(0f, 1f)
                if (a > 0.995f) continue
                val i = y * w + x
                out.y[i] = clampByte(img.y[i].u8() * a + yb.sample(fx, fy) * (1 - a))
            }
        }
        Parallel.forRows(img.ch) { y ->
            val fy = (2 * y + 1f) / f - 0.5f
            for (x in 0 until img.cw) {
                val fx = (2 * x + 1f) / f - 0.5f
                val a = fm.sample(fx, fy).coerceIn(0f, 1f)
                if (a > 0.995f) continue
                val i = y * img.cw + x
                out.u[i] = clampByte(img.u[i].u8() * a + ub.sample(fx, fy) * (1 - a))
                out.v[i] = clampByte(img.v[i].u8() * a + vb.sample(fx, fy) * (1 - a))
            }
        }
        return out
    }
}
