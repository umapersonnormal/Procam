package com.ultracamera.imaging

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Local tone mapping using an edge-aware low-resolution base layer (bilateral on a 1/16 grid).
 * Shadows can be lifted and highlights compressed with minimal halos, while fine detail rides on
 * top unchanged. Works on high-precision merged data, so lifting shadows does not posterize.
 */
object ToneMapping {

    data class Params(
        /** Target mean luma (0..255) for global exposure; <= 0 keeps global level. */
        val targetMean: Float = -1f,
        /** Max global gain allowed. */
        val maxGain: Float = 4f,
        /** 0..1 compression of the base layer in log space (0 = no local tone mapping). */
        val localCompression: Float = 0.25f,
        /** Extra shadow lift strength 0..1. */
        val shadowLift: Float = 0.15f,
        /** Highlight shoulder start (0..255). */
        val shoulder: Float = 215f,
        /** Chroma follows luma gain to this power (keeps saturation natural). */
        val chromaGainPower: Float = 0.55f,
    )

    fun apply(img: YuvF, p: Params) {
        val w = img.width
        val h = img.height
        val f = 16
        val sw = max(4, w / f)
        val sh = max(4, h / f)
        // Low-res log luminance.
        val small = FloatPlane(sw, sh)
        Parallel.forRows(sh) { y ->
            for (x in 0 until sw) {
                var acc = 0f
                var n = 0
                val y0 = y * h / sh
                val y1 = min(h, (y + 1) * h / sh)
                val x0 = x * w / sw
                val x1 = min(w, (x + 1) * w / sw)
                var yy = y0
                while (yy < y1) {
                    var xx = x0
                    while (xx < x1) { acc += img.y.data[yy * w + xx]; n++; xx += 2 }
                    yy += 2
                }
                small.data[y * sw + x] = ln(max(1f, acc / max(1, n)) / 255f)
            }
        }
        val base = Filters.bilateral(small, 4, 3f, 0.6f)
        var meanLog = 0f
        for (v in base.data) meanLog += v
        meanLog /= base.data.size
        var globalGain = 1f
        if (p.targetMean > 0f) {
            var mean = 0f
            for (v in small.data) mean += exp(v) * 255f
            mean /= small.data.size
            globalGain = (p.targetMean / max(1f, mean)).coerceIn(1f / p.maxGain, p.maxGain)
        }
        // Gain map at low-res.
        val gain = FloatPlane(sw, sh)
        for (i in gain.data.indices) {
            val b = base.data[i]
            var nb = b + (meanLog - b) * p.localCompression
            // Shadow lift: push dark bases up smoothly.
            val dark = max(0f, -1.6f - b) // below ~20% luminance
            nb += dark * p.shadowLift
            gain.data[i] = exp(nb - b) * globalGain
        }
        val shoulder = p.shoulder
        val range = 255f - shoulder
        Parallel.forRows(h) { y ->
            val fy = (y + 0.5f) * sh / h - 0.5f
            for (x in 0 until w) {
                val i = y * w + x
                val g = gain.sample((x + 0.5f) * sw / w - 0.5f, fy)
                var v = img.y.data[i] * g
                if (v > shoulder) v = shoulder + range * (1f - exp(-(v - shoulder) / range))
                img.y.data[i] = v
            }
        }
        val cw = img.cw
        val ch = img.ch
        Parallel.forRows(ch) { y ->
            val fy = (y * 2 + 1f) * sh / h - 0.5f
            for (x in 0 until cw) {
                val i = y * cw + x
                val g = gain.sample((x * 2 + 1f) * sw / w - 0.5f, fy).pow(p.chromaGainPower)
                img.u.data[i] = 128f + (img.u.data[i] - 128f) * g
                img.v.data[i] = 128f + (img.v.data[i] - 128f) * g
            }
        }
    }

    /** Smooth S-curve LUT. [contrast] in -1..1. */
    fun sCurve(contrast: Float, blackLift: Float = 0f, highlightRolloff: Float = 0f): IntArray {
        val lut = IntArray(256)
        for (i in 0 until 256) {
            var x = i / 255f
            if (contrast != 0f) {
                val k = 1f + kotlin.math.abs(contrast) * 1.2f
                val lo = sigmoid(0f, k)
                val hi = sigmoid(1f, k)
                val c = (sigmoid(x, k) - lo) / (hi - lo)
                x += (c - x) * contrast.coerceIn(-1f, 1f)
            }
            if (highlightRolloff > 0f && x > 0.75f) {
                val t = (x - 0.75f) / 0.25f
                x = 0.75f + 0.25f * (t - highlightRolloff * 0.35f * t * t)
            }
            x = blackLift + x * (1f - blackLift)
            lut[i] = (x * 255f + 0.5f).toInt().coerceIn(0, 255)
        }
        return lut
    }

    private fun sigmoid(t: Float, k: Float) = 1f / (1f + exp(-k * 4f * (t - 0.5f)))

    fun applyLut(img: YuvFrame, lut: IntArray) {
        Parallel.forChunks(img.width * img.height, 65536) { s, e ->
            for (i in s until e) img.y[i] = lut[img.y[i].u8()].toByte()
        }
    }
}
