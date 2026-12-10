package com.ultracamera.imaging

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Horizontal panorama stitcher: cylindrical projection, gyro-guided + image-based registration
 * of consecutive frames, gain compensation and feathered blending, then crop to the fully
 * covered rectangle.
 */
class PanoramaStitcher {

    class Result(val frame: YuvFrame, val framesUsed: Int)

    /**
     * @param frames frames in sweep order (left->right), all the same size.
     * @param focalPx horizontal focal length in pixels for these frames.
     * @param predictedShiftsPx optional gyro-predicted horizontal shift (pixels) between frame i-1 and i
     *        (index 0 ignored).
     */
    fun stitch(
        frames: List<YuvFrame>,
        focalPx: Float,
        predictedShiftsPx: FloatArray? = null,
        progress: ProgressListener = ProgressListener.NONE,
    ): Result {
        require(frames.size >= 2) { "Panorama needs at least two frames" }
        val w = frames[0].width
        val h = frames[0].height
        val warped = frames.mapIndexed { i, f ->
            progress.onProgress("warp", i.toFloat() / frames.size * 0.4f)
            cylindrical(f, focalPx)
        }
        // Register consecutive frames.
        val offX = IntArray(warped.size)
        val offY = IntArray(warped.size)
        for (i in 1 until warped.size) {
            val pred = predictedShiftsPx?.getOrNull(i)?.takeIf { it > 0f }
            val (dx, dy) = register(warped[i - 1], warped[i], pred)
            offX[i] = offX[i - 1] + dx
            offY[i] = offY[i - 1] + dy
            progress.onProgress("register", 0.4f + i.toFloat() / warped.size * 0.3f)
        }
        // Gain compensation: match mean luma in overlaps.
        val gains = FloatArray(warped.size) { 1f }
        for (i in 1 until warped.size) {
            val dx = offX[i] - offX[i - 1]
            val dy = offY[i] - offY[i - 1]
            var sa = 0L
            var sb = 0L
            var n = 0
            for (y in h / 4 until 3 * h / 4 step 4) {
                val yb = y - dy
                if (yb < 0 || yb >= h) continue
                for (x in max(0, dx) until w step 4) {
                    val xb = x - dx
                    if (xb < 0 || xb >= w) continue
                    val a = warped[i - 1].y[y * w + x].u8()
                    val b = warped[i].y[yb * w + xb].u8()
                    if (a in 8..247 && b in 8..247) { sa += a; sb += b; n++ }
                }
            }
            val ratio = if (n > 100 && sb > 0) sa.toFloat() / sb else 1f
            gains[i] = gains[i - 1] * ratio.coerceIn(0.7f, 1.4f)
        }
        val minX = offX.min()
        val maxX = offX.max()
        val minY = offY.min()
        val maxY = offY.max()
        val cwid = ((maxX - minX + w) and 1.inv())
        val chei = ((maxY - minY + h) and 1.inv())
        val accY = FloatArray(cwid * chei)
        val accW = FloatArray(cwid * chei)
        val ccw = cwid / 2
        val cch = chei / 2
        val accU = FloatArray(ccw * cch)
        val accV = FloatArray(ccw * cch)
        val accCW = FloatArray(ccw * cch)
        for ((k, f) in warped.withIndex()) {
            val ox = offX[k] - minX
            val oy = offY[k] - minY
            val g = gains[k]
            for (y in 0 until h) {
                val cy = y + oy
                if (cy >= chei) continue
                for (x in 0 until w) {
                    val v = f.y[y * w + x].u8()
                    if (v == 0 && isOutside(f, x, y)) continue
                    val cx = x + ox
                    if (cx >= cwid) continue
                    val wt = (min(x + 1, w - x).toFloat() / (w / 2)).coerceIn(0.001f, 1f).let { it * it }
                    val i = cy * cwid + cx
                    accY[i] += min(255f, v * g) * wt
                    accW[i] += wt
                }
            }
            for (y in 0 until f.ch) {
                val cy = y + oy / 2
                if (cy >= cch) continue
                for (x in 0 until f.cw) {
                    if (f.y[(2 * y) * w + 2 * x].u8() == 0 && isOutside(f, 2 * x, 2 * y)) continue
                    val cx = x + ox / 2
                    if (cx >= ccw) continue
                    val wt = (min(2 * x + 1, w - 2 * x).toFloat() / (w / 2)).coerceIn(0.001f, 1f).let { it * it }
                    val i = cy * ccw + cx
                    accU[i] += f.u[y * f.cw + x].u8() * wt
                    accV[i] += f.v[y * f.cw + x].u8() * wt
                    accCW[i] += wt
                }
            }
            progress.onProgress("blend", 0.7f + (k + 1f) / warped.size * 0.25f)
        }
        // Crop to the rectangle covered in every column.
        var top = 0
        var bottom = chei - 1
        var left = 0
        var right = cwid - 1
        while (left < right && columnCoverage(accW, cwid, chei, left) < 0.6f) left++
        while (right > left && columnCoverage(accW, cwid, chei, right) < 0.6f) right--
        fun rowCovered(y: Int): Boolean {
            var x = left
            while (x <= right) { if (accW[y * cwid + x] <= 0f) return false; x += 3 }
            return true
        }
        while (top < bottom && !rowCovered(top)) top++
        while (bottom > top && !rowCovered(bottom)) bottom--
        val outW = ((right - left + 1) and 1.inv()).coerceAtLeast(2)
        val outH = ((bottom - top + 1) and 1.inv()).coerceAtLeast(2)
        left = left and 1.inv(); top = top and 1.inv()
        val out = YuvFrame(outW, outH)
        for (y in 0 until outH) for (x in 0 until outW) {
            val i = (y + top) * cwid + (x + left)
            out.y[y * outW + x] = if (accW[i] > 0f) clampByte(accY[i] / accW[i]) else 0
        }
        for (y in 0 until outH / 2) for (x in 0 until outW / 2) {
            val i = (y + top / 2) * ccw + (x + left / 2)
            val ww = accCW.getOrElse(i) { 0f }
            out.u[y * (outW / 2) + x] = if (ww > 0f) clampByte(accU[i] / ww) else 128.toByte()
            out.v[y * (outW / 2) + x] = if (ww > 0f) clampByte(accV[i] / ww) else 128.toByte()
        }
        progress.onProgress("done", 1f)
        return Result(out, frames.size)
    }

    private fun columnCoverage(accW: FloatArray, cw: Int, ch: Int, x: Int): Float {
        var n = 0
        for (y in 0 until ch step 4) if (accW[y * cw + x] > 0f) n++
        return n / ((ch + 3) / 4f)
    }

    /** Marker for pixels outside the cylindrical footprint (chroma set to 0 there). */
    private fun isOutside(f: YuvFrame, x: Int, y: Int): Boolean = f.u[(y / 2) * f.cw + x / 2].toInt() == 0

    /** Projects a frame onto a cylinder of radius [focal]. */
    fun cylindrical(src: YuvFrame, focal: Float): YuvFrame {
        val w = src.width
        val h = src.height
        val cx = w / 2f
        val cy = h / 2f
        val out = YuvFrame(w, h)
        Parallel.forRows(h) { y ->
            for (x in 0 until w) {
                val theta = (x - cx) / focal
                val sx = focal * tan(theta) + cx
                val sy = (y - cy) / cos(theta) + cy
                out.y[y * w + x] = if (sx < 0 || sx > w - 1 || sy < 0 || sy > h - 1) 0 else clampByte(sampleBytes(src.y, w, h, sx, sy))
            }
        }
        val cw = src.cw
        val ch = src.ch
        Parallel.forRows(ch) { y ->
            for (x in 0 until cw) {
                val theta = (2 * x - cx) / focal
                val sx = focal * tan(theta) + cx
                val sy = (2 * y - cy) / cos(theta) + cy
                if (sx < 0 || sx > w - 1 || sy < 0 || sy > h - 1) {
                    out.u[y * cw + x] = 0; out.v[y * cw + x] = 0
                } else {
                    // Avoid exact 0 for valid chroma (0 marks "outside").
                    out.u[y * cw + x] = max(1, sampleBytes(src.u, cw, ch, sx / 2, sy / 2).roundToInt()).coerceAtMost(255).toByte()
                    out.v[y * cw + x] = clampByte(sampleBytes(src.v, cw, ch, sx / 2, sy / 2))
                }
            }
        }
        return out
    }

    /** Returns (dx, dy) such that pixel (x,y) in b corresponds to (x+dx, y+dy) in a. */
    private fun register(a: YuvFrame, b: YuvFrame, predicted: Float?): Pair<Int, Int> {
        val w = a.width
        val h = a.height
        val f = 4
        val sa = Filters.downsampleBytes(a.y, w, h, f)
        val sb = Filters.downsampleBytes(b.y, w, h, f)
        val sw = sa.width
        val sh = sa.height
        val xRange: IntRange = if (predicted != null) {
            val p = (predicted / f).roundToInt()
            max(sw / 10, p - sw / 6)..min(sw - sw / 10, p + sw / 6)
        } else (sw / 10)..(sw - sw / 10)
        val yR = sh / 12
        var best = Float.MAX_VALUE
        var bx = xRange.first
        var by = 0
        for (dy in -yR..yR) for (dx in xRange) {
            val c = overlapCost(sa, sb, dx, dy, 2)
            if (c < best) { best = c; bx = dx; by = dy }
        }
        // Refine at full resolution.
        var fx = bx * f
        var fy = by * f
        var bestF = Float.MAX_VALUE
        var rx = fx
        var ry = fy
        val fa = FloatPlane.fromBytes(w, h, a.y)
        val fb = FloatPlane.fromBytes(w, h, b.y)
        for (dy in -f..f) for (dx in -f..f) {
            val c = overlapCost(fa, fb, fx + dx, fy + dy, 3)
            if (c < bestF) { bestF = c; rx = fx + dx; ry = fy + dy }
        }
        fx = rx; fy = ry
        return fx to fy
    }

    private fun overlapCost(a: FloatPlane, b: FloatPlane, dx: Int, dy: Int, step: Int): Float {
        val w = a.width
        val h = a.height
        var acc = 0f
        var n = 0
        var y = max(0, dy) + h / 10
        val ye = min(h, h + dy) - h / 10
        while (y < ye) {
            val yb = y - dy
            var x = max(0, dx)
            while (x < w) {
                val xb = x - dx
                if (xb >= w) break
                val va = a.data[y * w + x]
                val vb = b.data[yb * w + xb]
                if (va > 0f && vb > 0f) { val d = va - vb; acc += d * d; n++ }
                x += step
            }
            y += step
        }
        return if (n < 50) Float.MAX_VALUE else acc / n + 1e-4f * abs(dy)
    }

    companion object {
        /** Focal length in pixels from horizontal field of view (radians). */
        fun focalFromFov(widthPx: Int, hfov: Float): Float = (widthPx / 2f) / tan(hfov / 2f)
        fun fovFromFocal(widthPx: Int, focalPx: Float): Float = 2f * atan(widthPx / 2f / focalPx)
    }
}
