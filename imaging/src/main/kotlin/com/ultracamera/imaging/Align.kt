package com.ultracamera.imaging

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Dense-ish motion field: one sub-pixel displacement per tile, bilinearly interpolated between
 * tile centres. For a reference pixel p, the matching pixel in the alternate frame is p + d(p).
 */
class MotionField(
    val width: Int,
    val height: Int,
    val tileSize: Int,
    val tilesX: Int,
    val tilesY: Int,
    val dx: FloatArray,
    val dy: FloatArray,
) {
    /** Writes displacement at (x, y) into out[0], out[1]. */
    fun at(x: Float, y: Float, out: FloatArray) {
        val fx = (x / tileSize - 0.5f).coerceIn(0f, (tilesX - 1).toFloat())
        val fy = (y / tileSize - 0.5f).coerceIn(0f, (tilesY - 1).toFloat())
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = min(x0 + 1, tilesX - 1)
        val y1 = min(y0 + 1, tilesY - 1)
        val ax = fx - x0
        val ay = fy - y0
        val i00 = y0 * tilesX + x0
        val i01 = y0 * tilesX + x1
        val i10 = y1 * tilesX + x0
        val i11 = y1 * tilesX + x1
        out[0] = (dx[i00] * (1 - ax) + dx[i01] * ax) * (1 - ay) + (dx[i10] * (1 - ax) + dx[i11] * ax) * ay
        out[1] = (dy[i00] * (1 - ax) + dy[i01] * ax) * (1 - ay) + (dy[i10] * (1 - ax) + dy[i11] * ax) * ay
    }

    val medianDx: Float get() = dx.sortedArray()[dx.size / 2]
    val medianDy: Float get() = dy.sortedArray()[dy.size / 2]

    /** Mean absolute displacement magnitude, a proxy for hand shake. */
    val meanMagnitude: Float get() {
        var s = 0f
        for (i in dx.indices) s += abs(dx[i]) + abs(dy[i])
        return s / dx.size
    }

    companion object {
        fun constant(width: Int, height: Int, tileSize: Int, gx: Float, gy: Float): MotionField {
            val tx = (width + tileSize - 1) / tileSize
            val ty = (height + tileSize - 1) / tileSize
            return MotionField(width, height, tileSize, tx, ty, FloatArray(tx * ty) { gx }, FloatArray(tx * ty) { gy })
        }
    }
}

/** Gaussian pyramid of a luma plane. level[0] is 1/2 resolution, level[i] is 1/2^(i+1). */
class LumaPyramid(val fullWidth: Int, val fullHeight: Int, val full: ByteArray, val levels: List<FloatPlane>) {
    companion object {
        fun build(luma: ByteArray, w: Int, h: Int, depth: Int = 4, lut: IntArray? = null): LumaPyramid {
            val src = if (lut == null) luma else ByteArray(w * h).also { out ->
                Parallel.forChunks(w * h, 65536) { s, e -> for (i in s until e) out[i] = lut[luma[i].u8()].toByte() }
            }
            val levels = ArrayList<FloatPlane>(depth)
            var cur = Filters.downsampleBytes(src, w, h, 2)
            levels.add(cur)
            for (i in 1 until depth) {
                if (cur.width < 32 || cur.height < 32) break
                cur = Filters.downsample2(cur)
                levels.add(cur)
            }
            return LumaPyramid(w, h, src, levels)
        }
    }
}

/**
 * Coarse-to-fine tile-based aligner (pyramid block matching with sub-pixel refinement),
 * similar in spirit to burst-photography alignment described in the literature
 * (Hasinoff et al. 2016), implemented independently.
 */
class Aligner(
    private val tileSize: Int = 64,
    private val coarseSearch: Int = 10,
    private val refineSearch: Int = 2,
    private val subPixel: Boolean = true,
) {

    /** Estimates a single global translation (full-res pixels). */
    fun globalShift(ref: LumaPyramid, alt: LumaPyramid): FloatArray {
        val lvl = ref.levels.size - 1
        val r = ref.levels[lvl]
        val a = alt.levels[lvl]
        var best = Float.MAX_VALUE
        var bx = 0
        var by = 0
        val margin = coarseSearch
        for (dy in -coarseSearch..coarseSearch) for (dx in -coarseSearch..coarseSearch) {
            val c = cost(r, a, margin, margin, r.width - margin, r.height - margin, dx, dy, 1)
            if (c < best) { best = c; bx = dx; by = dy }
        }
        var gx = bx.toFloat()
        var gy = by.toFloat()
        // Refine down the pyramid globally.
        for (l in lvl - 1 downTo 0) {
            gx *= 2; gy *= 2
            val rl = ref.levels[l]
            val al = alt.levels[l]
            var bb = Float.MAX_VALUE
            var ox = 0
            var oy = 0
            val m = 4
            val step = max(1, rl.width / 400)
            for (dy in -1..1) for (dx in -1..1) {
                val c = cost(rl, al, m, m, rl.width - m, rl.height - m, gx.toInt() + dx, gy.toInt() + dy, step)
                if (c < bb) { bb = c; ox = dx; oy = dy }
            }
            gx += ox; gy += oy
        }
        return floatArrayOf(gx * 2, gy * 2)
    }

    /** Full local alignment of [alt] to [ref]. */
    fun align(ref: LumaPyramid, alt: LumaPyramid, globalOnly: Boolean = false): MotionField {
        val w = ref.fullWidth
        val h = ref.fullHeight
        val g = globalShift(ref, alt)
        val field = MotionField.constant(w, h, tileSize, g[0], g[1])
        if (globalOnly) {
            if (subPixel) refineFullRes(ref, alt, field, globalOnly = true)
            return field
        }
        val tx = field.tilesX
        val ty = field.tilesY
        val n = tx * ty
        // Level displacements are stored in full-res units in the field and converted per level.
        for (l in ref.levels.size - 1 downTo 0) {
            val rl = ref.levels[l]
            val al = alt.levels[l]
            val scale = 1 shl (l + 1)
            val half = max(6, tileSize / scale / 2 + 2)
            val radius = if (l == ref.levels.size - 1) refineSearch + 1 else refineSearch
            val newDx = FloatArray(n)
            val newDy = FloatArray(n)
            Parallel.forChunks(n, 4) { s, e ->
                for (t in s until e) {
                    val cx = ((t % tx) + 0.5f) * tileSize / scale
                    val cy = ((t / tx) + 0.5f) * tileSize / scale
                    val x0 = (cx - half).toInt().coerceAtLeast(0)
                    val y0 = (cy - half).toInt().coerceAtLeast(0)
                    val x1 = (cx + half).toInt().coerceAtMost(rl.width)
                    val y1 = (cy + half).toInt().coerceAtMost(rl.height)
                    if (x1 - x0 < 4 || y1 - y0 < 4) {
                        newDx[t] = field.dx[t]; newDy[t] = field.dy[t]; continue
                    }
                    // Candidates: own previous estimate and neighbours' (helps flat regions).
                    var bestC = Float.MAX_VALUE
                    var bx = 0
                    var by = 0
                    val txi = t % tx
                    val tyi = t / tx
                    val cands = IntArray(10)
                    var nc = 0
                    fun addCand(i: Int) {
                        val ix = Math.round(field.dx[i] / scale)
                        val iy = Math.round(field.dy[i] / scale)
                        for (k in 0 until nc step 2) if (cands[k] == ix && cands[k + 1] == iy) return
                        if (nc < cands.size) { cands[nc++] = ix; cands[nc++] = iy }
                    }
                    addCand(t)
                    if (txi > 0) addCand(t - 1)
                    if (txi < tx - 1) addCand(t + 1)
                    if (tyi > 0) addCand(t - tx)
                    if (tyi < ty - 1) addCand(t + tx)
                    for (k in 0 until nc step 2) {
                        for (dy in -radius..radius) for (dx in -radius..radius) {
                            val ox = cands[k] + dx
                            val oy = cands[k + 1] + dy
                            val c = cost(rl, al, x0, y0, x1, y1, ox, oy, 1)
                            if (c < bestC) { bestC = c; bx = ox; by = oy }
                        }
                    }
                    newDx[t] = (bx * scale).toFloat()
                    newDy[t] = (by * scale).toFloat()
                }
            }
            System.arraycopy(newDx, 0, field.dx, 0, n)
            System.arraycopy(newDy, 0, field.dy, 0, n)
        }
        medianFilter(field)
        stabilizeFlatTiles(ref, field)
        if (subPixel) refineFullRes(ref, alt, field, globalOnly = false)
        return field
    }

    /** Full-resolution +-1 search with parabolic sub-pixel fit. */
    private fun refineFullRes(ref: LumaPyramid, alt: LumaPyramid, field: MotionField, globalOnly: Boolean) {
        val w = ref.fullWidth
        val h = ref.fullHeight
        val r = ref.full
        val a = alt.full
        val tiles = if (globalOnly) 1 else field.tilesX * field.tilesY
        val outDx = FloatArray(tiles)
        val outDy = FloatArray(tiles)
        Parallel.forChunks(tiles, 4) { s, e ->
            val costs = FloatArray(9)
            for (t in s until e) {
                val x0: Int; val y0: Int; val x1: Int; val y1: Int
                if (globalOnly) {
                    x0 = w / 8; y0 = h / 8; x1 = w - w / 8; y1 = h - h / 8
                } else {
                    val tx = t % field.tilesX
                    val ty = t / field.tilesX
                    x0 = tx * tileSize; y0 = ty * tileSize
                    x1 = min(w, x0 + tileSize); y1 = min(h, y0 + tileSize)
                }
                val bx = Math.round(field.dx[t])
                val by = Math.round(field.dy[t])
                val step = if (globalOnly) max(2, (x1 - x0) / 300) else 2
                var k = 0
                for (dy in -1..1) for (dx in -1..1) {
                    costs[k++] = costBytes(r, a, w, h, x0, y0, x1, y1, bx + dx, by + dy, step)
                }
                var minK = 4
                for (i in 0 until 9) if (costs[i] < costs[minK]) minK = i
                var cx = bx + (minK % 3 - 1)
                var cy = by + (minK / 3 - 1)
                var subX = 0f
                var subY = 0f
                if (minK == 4) {
                    subX = parabola(costs[3], costs[4], costs[5])
                    subY = parabola(costs[1], costs[4], costs[7])
                } else {
                    // Re-centre once on the new minimum.
                    val c = FloatArray(5)
                    c[0] = costBytes(r, a, w, h, x0, y0, x1, y1, cx - 1, cy, step)
                    c[1] = costBytes(r, a, w, h, x0, y0, x1, y1, cx, cy, step)
                    c[2] = costBytes(r, a, w, h, x0, y0, x1, y1, cx + 1, cy, step)
                    c[3] = costBytes(r, a, w, h, x0, y0, x1, y1, cx, cy - 1, step)
                    c[4] = costBytes(r, a, w, h, x0, y0, x1, y1, cx, cy + 1, step)
                    if (c[0] < c[1] && c[0] < c[2]) { cx -= 1 } else if (c[2] < c[1] && c[2] < c[0]) { cx += 1 } else subX = parabola(c[0], c[1], c[2])
                    if (c[3] < c[1] && c[3] < c[4]) { cy -= 1 } else if (c[4] < c[1] && c[4] < c[3]) { cy += 1 } else subY = parabola(c[3], c[1], c[4])
                }
                // Gradient-based (Lucas-Kanade) refinement: unbiased sub-pixel estimate.
                val lk = lucasKanade(r, a, w, h, x0, y0, x1, y1, cx + subX, cy + subY, step)
                if (lk != null && abs(lk[0] - cx) <= 1.5f && abs(lk[1] - cy) <= 1.5f) {
                    subX = lk[0] - cx; subY = lk[1] - cy
                }
                outDx[t] = cx + subX
                outDy[t] = cy + subY
            }
        }
        if (globalOnly) {
            field.dx.fill(outDx[0]); field.dy.fill(outDy[0])
        } else {
            System.arraycopy(outDx, 0, field.dx, 0, tiles)
            System.arraycopy(outDy, 0, field.dy, 0, tiles)
        }
    }

    /** Iterative Lucas-Kanade translation refinement on 8-bit planes. Returns null for flat regions. */
    private fun lucasKanade(r: ByteArray, a: ByteArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int,
                            startX: Float, startY: Float, step: Int): FloatArray? {
        var hxx = 0.0
        var hxy = 0.0
        var hyy = 0.0
        val xs = max(1, x0)
        val ys = max(1, y0)
        val xe = min(w - 1, x1)
        val ye = min(h - 1, y1)
        var y = ys
        while (y < ye) {
            var x = xs
            while (x < xe) {
                val i = y * w + x
                val gx = (r[i + 1].u8() - r[i - 1].u8()) * 0.5
                val gy = (r[i + w].u8() - r[i - w].u8()) * 0.5
                hxx += gx * gx; hxy += gx * gy; hyy += gy * gy
                x += step
            }
            y += step
        }
        val det = hxx * hyy - hxy * hxy
        if (det < 1e-3 * (hxx + hyy) * (hxx + hyy) || hxx + hyy < 50.0) return null
        var dx = startX
        var dy = startY
        repeat(4) {
            var bx = 0.0
            var by = 0.0
            var yy = ys
            while (yy < ye) {
                val sy = yy + dy
                if (sy < 0f || sy > h - 1) { yy += step; continue }
                var xx = xs
                while (xx < xe) {
                    val sx = xx + dx
                    if (sx >= 0f && sx <= w - 1) {
                        val i = yy * w + xx
                        val gx = (r[i + 1].u8() - r[i - 1].u8()) * 0.5
                        val gy = (r[i + w].u8() - r[i - w].u8()) * 0.5
                        val it = sampleBytes(a, w, h, sx, sy) - r[i].u8()
                        bx += gx * it; by += gy * it
                    }
                    xx += step
                }
                yy += step
            }
            val ux = -(hyy * bx - hxy * by) / det
            val uy = -(hxx * by - hxy * bx) / det
            dx += ux.toFloat().coerceIn(-0.5f, 0.5f)
            dy += uy.toFloat().coerceIn(-0.5f, 0.5f)
            if (abs(ux) < 0.01 && abs(uy) < 0.01) return floatArrayOf(dx, dy)
        }
        return floatArrayOf(dx, dy)
    }

    private fun parabola(cm: Float, c0: Float, cp: Float): Float {
        val den = cm - 2 * c0 + cp
        if (den <= 1e-9f) return 0f
        return (0.5f * (cm - cp) / den).coerceIn(-0.5f, 0.5f)
    }

    /** 3x3 median filter on the tile displacement field (removes outliers). */
    private fun medianFilter(f: MotionField) {
        val tx = f.tilesX
        val ty = f.tilesY
        val ndx = f.dx.copyOf()
        val ndy = f.dy.copyOf()
        val bx = FloatArray(9)
        val by = FloatArray(9)
        for (y in 0 until ty) for (x in 0 until tx) {
            var k = 0
            for (j in -1..1) for (i in -1..1) {
                val xx = min(tx - 1, max(0, x + i))
                val yy = min(ty - 1, max(0, y + j))
                bx[k] = f.dx[yy * tx + xx]; by[k] = f.dy[yy * tx + xx]; k++
            }
            val ox = f.dx[y * tx + x]
            val oy = f.dy[y * tx + x]
            bx.sort(); by.sort()
            // Only replace clear outliers so real local motion is preserved.
            if (abs(ox - bx[4]) > 2f * (1 shl 1) || abs(oy - by[4]) > 2f * (1 shl 1)) {
                ndx[y * tx + x] = bx[4]; ndy[y * tx + x] = by[4]
            }
        }
        System.arraycopy(ndx, 0, f.dx, 0, ndx.size)
        System.arraycopy(ndy, 0, f.dy, 0, ndy.size)
    }

    /** Tiles without texture cannot be matched reliably: use neighbourhood median instead. */
    private fun stabilizeFlatTiles(ref: LumaPyramid, f: MotionField) {
        val lvl = ref.levels[0]
        val tx = f.tilesX
        val ty = f.tilesY
        val flat = BooleanArray(tx * ty)
        for (t in 0 until tx * ty) {
            val x0 = (t % tx) * tileSize / 2
            val y0 = (t / tx) * tileSize / 2
            val x1 = min(lvl.width, x0 + tileSize / 2)
            val y1 = min(lvl.height, y0 + tileSize / 2)
            var s = 0f
            var s2 = 0f
            var n = 0
            for (y in y0 until y1 step 2) for (x in x0 until x1 step 2) {
                val v = lvl.data[y * lvl.width + x]; s += v; s2 += v * v; n++
            }
            if (n > 0) {
                val m = s / n
                flat[t] = (s2 / n - m * m) < 2.5e-5f // ~1.3 DN std in 8 bit
            }
        }
        val gdx = f.medianDx
        val gdy = f.medianDy
        for (t in 0 until tx * ty) if (flat[t]) { f.dx[t] = gdx; f.dy[t] = gdy }
    }

    companion object {
        /** Mean squared difference between ref and alt shifted by (dx,dy) over a window (float planes). */
        fun cost(r: FloatPlane, a: FloatPlane, x0: Int, y0: Int, x1: Int, y1: Int, dx: Int, dy: Int, step: Int): Float {
            val w = r.width
            val aw = a.width
            val ah = a.height
            val ys = max(y0, -dy)
            val ye = min(y1, ah - dy)
            val xs = max(x0, -dx)
            val xe = min(x1, aw - dx)
            if (xe - xs < 2 || ye - ys < 2) return Float.MAX_VALUE
            var acc = 0f
            var n = 0
            var y = ys
            while (y < ye) {
                var ri = y * w + xs
                var ai = (y + dy) * aw + xs + dx
                var x = xs
                while (x < xe) {
                    val d = r.data[ri] - a.data[ai]
                    acc += d * d
                    ri += step; ai += step; x += step; n++
                }
                y += step
            }
            return acc / n
        }

        fun costBytes(r: ByteArray, a: ByteArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, dx: Int, dy: Int, step: Int): Float {
            val ys = max(y0, -dy)
            val ye = min(y1, h - dy)
            val xs = max(x0, -dx)
            val xe = min(x1, w - dx)
            if (xe - xs < 2 || ye - ys < 2) return Float.MAX_VALUE
            var acc = 0L
            var n = 0
            var y = ys
            while (y < ye) {
                var ri = y * w + xs
                var ai = (y + dy) * w + xs + dx
                var x = xs
                while (x < xe) {
                    val d = r[ri].u8() - a[ai].u8()
                    acc += d * d
                    ri += step; ai += step; x += step; n++
                }
                y += step
            }
            return acc.toFloat() / n
        }

        /** Warps an alternate frame onto the reference grid (bilinear). */
        fun warp(alt: YuvFrame, field: MotionField): YuvFrame {
            val w = alt.width
            val h = alt.height
            val out = YuvFrame(w, h)
            Parallel.forRows(h) { y ->
                val d = FloatArray(2)
                for (x in 0 until w) {
                    field.at(x.toFloat(), y.toFloat(), d)
                    out.y[y * w + x] = clampByte(sampleBytesCubic(alt.y, w, h, x + d[0], y + d[1]))
                }
            }
            val cw = alt.cw
            val ch = alt.ch
            Parallel.forRows(ch) { y ->
                val d = FloatArray(2)
                for (x in 0 until cw) {
                    field.at(x * 2f + 0.5f, y * 2f + 0.5f, d)
                    val sx = x + d[0] * 0.5f
                    val sy = y + d[1] * 0.5f
                    out.u[y * cw + x] = clampByte(sampleBytes(alt.u, cw, ch, sx, sy))
                    out.v[y * cw + x] = clampByte(sampleBytes(alt.v, cw, ch, sx, sy))
                }
            }
            return out
        }
    }
}
