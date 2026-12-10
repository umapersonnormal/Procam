package com.ultracamera.imaging

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Basic separable filters and resizing helpers on [FloatPlane]. */
object Filters {

    /** Normalized 1-D Gaussian kernel. */
    fun gaussianKernel(sigma: Float): FloatArray {
        val r = max(1, (sigma * 3f).roundToInt())
        val k = FloatArray(2 * r + 1)
        var sum = 0f
        for (i in -r..r) {
            val v = exp(-(i * i) / (2f * sigma * sigma))
            k[i + r] = v
            sum += v
        }
        for (i in k.indices) k[i] /= sum
        return k
    }

    /** Separable convolution with clamp-to-edge borders. */
    fun convolveSeparable(src: FloatPlane, kernel: FloatArray): FloatPlane {
        val w = src.width
        val h = src.height
        val r = kernel.size / 2
        val tmp = FloatArray(w * h)
        val s = src.data
        Parallel.forRows(h) { y ->
            val row = y * w
            for (x in 0 until w) {
                var acc = 0f
                if (x >= r && x < w - r) {
                    var i = row + x - r
                    for (k in kernel) { acc += s[i++] * k }
                } else {
                    for (k in -r..r) {
                        val xx = min(w - 1, max(0, x + k))
                        acc += s[row + xx] * kernel[k + r]
                    }
                }
                tmp[row + x] = acc
            }
        }
        val out = FloatPlane(w, h)
        val o = out.data
        Parallel.forRows(h) { y ->
            for (x in 0 until w) {
                var acc = 0f
                for (k in -r..r) {
                    val yy = min(h - 1, max(0, y + k))
                    acc += tmp[yy * w + x] * kernel[k + r]
                }
                o[y * w + x] = acc
            }
        }
        return out
    }

    fun gaussianBlur(src: FloatPlane, sigma: Float): FloatPlane =
        if (sigma <= 0.01f) src.copy() else convolveSeparable(src, gaussianKernel(sigma))

    /** O(1)-per-pixel box blur of radius r using running sums (clamped edges). */
    fun boxBlur(src: FloatPlane, r: Int): FloatPlane {
        if (r <= 0) return src.copy()
        val w = src.width
        val h = src.height
        val tmp = FloatArray(w * h)
        val s = src.data
        val norm = 1f / (2 * r + 1)
        Parallel.forRows(h) { y ->
            val row = y * w
            var acc = 0f
            for (k in -r..r) acc += s[row + min(w - 1, max(0, k))]
            for (x in 0 until w) {
                tmp[row + x] = acc * norm
                val add = min(w - 1, x + r + 1)
                val sub = max(0, x - r)
                acc += s[row + add] - s[row + sub]
            }
        }
        val out = FloatPlane(w, h)
        val o = out.data
        Parallel.forChunks(w, 16) { xs, xe ->
            for (x in xs until xe) {
                var acc = 0f
                for (k in -r..r) acc += tmp[min(h - 1, max(0, k)) * w + x]
                for (y in 0 until h) {
                    o[y * w + x] = acc * norm
                    val add = min(h - 1, y + r + 1)
                    val sub = max(0, y - r)
                    acc += tmp[add * w + x] - tmp[sub * w + x]
                }
            }
        }
        return out
    }

    /** 2x downsample with a [1 3 3 1]/8 separable prefilter (good anti-aliasing, cheap). */
    fun downsample2(src: FloatPlane): FloatPlane {
        val w = src.width
        val h = src.height
        val ow = max(1, w / 2)
        val oh = max(1, h / 2)
        val out = FloatPlane(ow, oh)
        val o = out.data
        Parallel.forRows(oh) { y ->
            val sy = y * 2
            for (x in 0 until ow) {
                val sx = x * 2
                var acc = 0f
                for (j in -1..2) {
                    val wy = if (j == -1 || j == 2) 1f else 3f
                    val yy = min(h - 1, max(0, sy + j))
                    val row = yy * w
                    acc += wy * (src.data[row + min(w - 1, max(0, sx - 1))] +
                        3f * src.data[row + sx] +
                        3f * src.data[row + min(w - 1, sx + 1)] +
                        src.data[row + min(w - 1, sx + 2)])
                }
                o[y * ow + x] = acc / 64f
            }
        }
        return out
    }

    /** Bilinear upsample to an explicit size. */
    fun resizeBilinear(src: FloatPlane, ow: Int, oh: Int): FloatPlane {
        val out = FloatPlane(ow, oh)
        val sx = src.width.toFloat() / ow
        val sy = src.height.toFloat() / oh
        Parallel.forRows(oh) { y ->
            val fy = (y + 0.5f) * sy - 0.5f
            for (x in 0 until ow) {
                val fx = (x + 0.5f) * sx - 0.5f
                out.data[y * ow + x] = src.sample(fx, fy)
            }
        }
        return out
    }

    /** Downsample an 8-bit plane by an integer factor using box averaging -> float 0..1. */
    fun downsampleBytes(src: ByteArray, w: Int, h: Int, factor: Int): FloatPlane {
        val ow = w / factor
        val oh = h / factor
        val out = FloatPlane(ow, oh)
        val norm = 1f / (factor * factor * 255f)
        Parallel.forRows(oh) { y ->
            for (x in 0 until ow) {
                var acc = 0
                for (j in 0 until factor) {
                    val row = (y * factor + j) * w + x * factor
                    for (i in 0 until factor) acc += src[row + i].u8()
                }
                out.data[y * ow + x] = acc * norm
            }
        }
        return out
    }

    /** Absolute Laplacian response (used as a contrast measure). */
    fun laplacianAbs(src: FloatPlane): FloatPlane {
        val w = src.width
        val h = src.height
        val out = FloatPlane(w, h)
        Parallel.forRows(h) { y ->
            for (x in 0 until w) {
                val c = src.data[y * w + x]
                val l = src.at(x - 1, y) + src.at(x + 1, y) + src.at(x, y - 1) + src.at(x, y + 1) - 4 * c
                out.data[y * w + x] = abs(l)
            }
        }
        return out
    }

    /** Edge-preserving smoothing on a small image (bilateral). Intended for low-res guidance maps. */
    fun bilateral(src: FloatPlane, radius: Int, sigmaS: Float, sigmaR: Float): FloatPlane {
        val w = src.width
        val h = src.height
        val out = FloatPlane(w, h)
        val spatial = FloatArray((2 * radius + 1) * (2 * radius + 1))
        var idx = 0
        for (j in -radius..radius) for (i in -radius..radius) {
            spatial[idx++] = exp(-(i * i + j * j) / (2f * sigmaS * sigmaS))
        }
        val inv2r = 1f / (2f * sigmaR * sigmaR)
        Parallel.forRows(h) { y ->
            for (x in 0 until w) {
                val c = src.data[y * w + x]
                var acc = 0f
                var wsum = 0f
                var k = 0
                for (j in -radius..radius) {
                    val yy = min(h - 1, max(0, y + j))
                    for (i in -radius..radius) {
                        val xx = min(w - 1, max(0, x + i))
                        val v = src.data[yy * w + xx]
                        val d = v - c
                        val wt = spatial[k++] * exp(-d * d * inv2r)
                        acc += v * wt
                        wsum += wt
                    }
                }
                out.data[y * w + x] = acc / wsum
            }
        }
        return out
    }
}
