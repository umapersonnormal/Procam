package com.ultracamera.imaging

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Integer crop rectangle in pixel coordinates. */
data class CropRect(val left: Int, val top: Int, val width: Int, val height: Int)

/** High-quality resampling, cropping and rotation of planar images. */
object Resample {

    private fun lanczos(x: Float, a: Int): Float {
        if (x == 0f) return 1f
        val ax = abs(x)
        if (ax >= a) return 0f
        val px = (PI * x).toFloat()
        return (a * sin(px) * sin(px / a) / (px * px)).toFloat()
    }

    /** Precomputed separable filter taps for one axis. */
    private class Taps(val start: IntArray, val count: Int, val weights: FloatArray)

    private fun taps(srcLen: Int, srcOffset: Float, srcSpan: Float, dstLen: Int, a: Int): Taps {
        val scale = srcSpan / dstLen
        val support = if (scale > 1f) a * scale else a.toFloat()
        val fscale = if (scale > 1f) 1f / scale else 1f
        val count = ceil(support * 2).toInt() + 1
        val start = IntArray(dstLen)
        val weights = FloatArray(dstLen * count)
        for (i in 0 until dstLen) {
            val center = srcOffset + (i + 0.5f) * scale - 0.5f
            val s = floor(center - support).toInt() + 1
            start[i] = s
            var sum = 0f
            for (k in 0 until count) {
                val wv = lanczos((s + k - center) * fscale, a)
                weights[i * count + k] = wv
                sum += wv
            }
            if (sum != 0f) for (k in 0 until count) weights[i * count + k] /= sum
        }
        return Taps(start, count, weights)
    }

    /**
     * Lanczos-3 resample of an 8-bit plane region [crop] to (ow x oh).
     * Down-scaling widens the kernel (proper anti-aliasing); up-scaling interpolates.
     */
    fun resamplePlane(src: ByteArray, sw: Int, sh: Int, crop: CropRect, ow: Int, oh: Int, a: Int = 3): ByteArray {
        val tx = taps(sw, crop.left.toFloat(), crop.width.toFloat(), ow, a)
        val ty = taps(sh, crop.top.toFloat(), crop.height.toFloat(), oh, a)
        // Rows of the source we need.
        val y0 = max(0, ty.start[0])
        val y1 = min(sh - 1, ty.start[oh - 1] + ty.count - 1)
        val rows = y1 - y0 + 1
        val tmp = FloatArray(rows * ow)
        Parallel.forRows(rows) { r ->
            val sy = y0 + r
            val row = sy * sw
            for (x in 0 until ow) {
                val s = tx.start[x]
                var acc = 0f
                val base = x * tx.count
                for (k in 0 until tx.count) {
                    val xx = min(sw - 1, max(0, s + k))
                    acc += src[row + xx].u8() * tx.weights[base + k]
                }
                tmp[r * ow + x] = acc
            }
        }
        val out = ByteArray(ow * oh)
        Parallel.forRows(oh) { y ->
            val s = ty.start[y]
            val base = y * ty.count
            for (x in 0 until ow) {
                var acc = 0f
                for (k in 0 until ty.count) {
                    val yy = min(y1, max(y0, s + k)) - y0
                    acc += tmp[yy * ow + x] * ty.weights[base + k]
                }
                out[y * ow + x] = clampByte(acc)
            }
        }
        return out
    }

    /** Float variant (no quantization) used inside pipelines. */
    fun resampleFloat(src: FloatPlane, crop: CropRect, ow: Int, oh: Int, a: Int = 3): FloatPlane {
        val sw = src.width
        val sh = src.height
        val tx = taps(sw, crop.left.toFloat(), crop.width.toFloat(), ow, a)
        val ty = taps(sh, crop.top.toFloat(), crop.height.toFloat(), oh, a)
        val y0 = max(0, ty.start[0])
        val y1 = min(sh - 1, ty.start[oh - 1] + ty.count - 1)
        val rows = y1 - y0 + 1
        val tmp = FloatArray(rows * ow)
        Parallel.forRows(rows) { r ->
            val row = (y0 + r) * sw
            for (x in 0 until ow) {
                val s = tx.start[x]
                var acc = 0f
                val base = x * tx.count
                for (k in 0 until tx.count) acc += src.data[row + min(sw - 1, max(0, s + k))] * tx.weights[base + k]
                tmp[r * ow + x] = acc
            }
        }
        val out = FloatPlane(ow, oh)
        Parallel.forRows(oh) { y ->
            val s = ty.start[y]
            val base = y * ty.count
            for (x in 0 until ow) {
                var acc = 0f
                for (k in 0 until ty.count) acc += tmp[(min(y1, max(y0, s + k)) - y0) * ow + x] * ty.weights[base + k]
                out.data[y * ow + x] = acc
            }
        }
        return out
    }

    /** Resamples a whole YUV frame (crop in luma coordinates; must be even-aligned). */
    fun resample(src: YuvFrame, crop: CropRect, ow: Int, oh: Int): YuvFrame {
        require(ow % 2 == 0 && oh % 2 == 0)
        val c = evenCrop(crop)
        val y = resamplePlane(src.y, src.width, src.height, c, ow, oh)
        val cc = CropRect(c.left / 2, c.top / 2, c.width / 2, c.height / 2)
        val u = resamplePlane(src.u, src.cw, src.ch, cc, ow / 2, oh / 2)
        val v = resamplePlane(src.v, src.cw, src.ch, cc, ow / 2, oh / 2)
        return YuvFrame(ow, oh, y, u, v)
    }

    fun evenCrop(c: CropRect) = CropRect(c.left and 1.inv(), c.top and 1.inv(), c.width and 1.inv(), c.height and 1.inv())

    /** Plain crop (no resampling). */
    fun crop(src: YuvFrame, crop: CropRect): YuvFrame {
        val c = evenCrop(crop)
        val out = YuvFrame(c.width, c.height)
        for (y in 0 until c.height) System.arraycopy(src.y, (c.top + y) * src.width + c.left, out.y, y * c.width, c.width)
        val cw = c.width / 2
        for (y in 0 until c.height / 2) {
            val so = (c.top / 2 + y) * src.cw + c.left / 2
            System.arraycopy(src.u, so, out.u, y * cw, cw)
            System.arraycopy(src.v, so, out.v, y * cw, cw)
        }
        return out
    }

    /** Largest centred crop of (w x h) with aspect ratio [aw]:[ah]. */
    fun centeredAspectCrop(w: Int, h: Int, aw: Int, ah: Int): CropRect {
        val target = aw.toDouble() / ah
        val cur = w.toDouble() / h
        return if (cur > target) {
            val nw = ((h * target).toInt()) and 1.inv()
            CropRect(((w - nw) / 2) and 1.inv(), 0, nw, h)
        } else {
            val nh = ((w / target).toInt()) and 1.inv()
            CropRect(0, ((h - nh) / 2) and 1.inv(), w, nh)
        }
    }

    /** Rotates clockwise by 0/90/180/270 degrees. */
    fun rotate(src: YuvFrame, degrees: Int): YuvFrame {
        val d = ((degrees % 360) + 360) % 360
        if (d == 0) return src
        val (ow, oh) = if (d == 180) src.width to src.height else src.height to src.width
        val out = YuvFrame(ow, oh)
        rotatePlane(src.y, src.width, src.height, out.y, d)
        rotatePlane(src.u, src.cw, src.ch, out.u, d)
        rotatePlane(src.v, src.cw, src.ch, out.v, d)
        return out
    }

    fun rotatePlane(src: ByteArray, w: Int, h: Int, dst: ByteArray, degrees: Int) {
        when (degrees) {
            90 -> Parallel.forRows(h) { y -> for (x in 0 until w) dst[x * h + (h - 1 - y)] = src[y * w + x] }
            180 -> Parallel.forRows(h) { y -> for (x in 0 until w) dst[(h - 1 - y) * w + (w - 1 - x)] = src[y * w + x] }
            270 -> Parallel.forRows(h) { y -> for (x in 0 until w) dst[(w - 1 - x) * h + y] = src[y * w + x] }
            else -> System.arraycopy(src, 0, dst, 0, w * h)
        }
    }

    /** Horizontal mirror (front camera selfies). */
    fun mirror(src: YuvFrame): YuvFrame {
        val out = YuvFrame(src.width, src.height)
        fun m(s: ByteArray, d: ByteArray, w: Int, h: Int) = Parallel.forRows(h) { y ->
            for (x in 0 until w) d[y * w + x] = s[y * w + (w - 1 - x)]
        }
        m(src.y, out.y, src.width, src.height)
        m(src.u, out.u, src.cw, src.ch)
        m(src.v, out.v, src.cw, src.ch)
        return out
    }
}
