package com.ultracamera.imaging

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Multi-frame super-resolution by robust kernel splatting ("drizzle"-style reconstruction).
 *
 * Hand-held bursts contain natural sub-pixel offsets between frames. After sub-pixel alignment
 * each input sample is accumulated at its true position on a finer output grid using a narrow
 * Gaussian kernel. Samples inconsistent with the reference neighbourhood (moving objects) are
 * down-weighted. Output pixels that received too little data fall back to a Lanczos upscale of
 * the noise-reduced merge, so the result never contains holes.
 *
 * IMPORTANT (honesty): the output is a reconstruction/upscale, never a native capture. Callers
 * must label files produced here as super-resolved.
 */
class SuperResolution(
    private val kernelSigma: Float = 0.25f, // in input-pixel units (tuned on synthetic bursts, see SrTuning)
    private val sharpenOverride: Float = -1f,
    private val tile: Int = 256,
) {

    class Result(val frame: YuvFrame, val coverage: Float, val meanShift: Float)

    /**
     * @param frames burst frames (same size), already exposure-matched.
     * @param merged robust multi-frame merge of the same burst (reference grid).
     * @param fields motion fields of every non-reference frame (same order as frames without ref).
     * @param crop region of the reference frame to reconstruct.
     * @param ow output width, [oh] output height (both even).
     */
    fun reconstruct(
        frames: List<YuvFrame>,
        referenceIndex: Int,
        merged: YuvF,
        fields: List<MotionField>,
        crop: CropRect,
        ow: Int,
        oh: Int,
        sharpenAmount: Float = 0.6f,
        progress: ProgressListener = ProgressListener.NONE,
        cancelled: () -> Boolean = { false },
    ): Result {
        val w = frames[0].width
        val h = frames[0].height
        val sx = ow.toFloat() / crop.width
        val sy = oh.toFloat() / crop.height
        val sigma = Stats.estimateNoiseSigma(frames[referenceIndex].y, w, h)
        val tol = 2.5f * sigma + 3f

        // Fallback / guide: Lanczos upscale of the merged luma.
        progress.onProgress("upscale", 0f)
        val guide = Resample.resampleFloat(merged.y, crop, ow, oh)

        // Per-frame field list aligned to frame indices.
        val frameFields = arrayOfNulls<MotionField>(frames.size)
        var k = 0
        for (i in frames.indices) if (i != referenceIndex) frameFields[i] = fields[k++]

        val outY = ByteArray(ow * oh)
        val tilesX = (ow + tile - 1) / tile
        val tilesY = (oh + tile - 1) / tile
        val totalTiles = tilesX * tilesY
        val doneTiles = java.util.concurrent.atomic.AtomicInteger()
        val covered = java.util.concurrent.atomic.AtomicLong()
        // Kernel radius in output pixels.
        val sigOut = kernelSigma * max(sx, sy)
        val rad = max(1, ceil(2.0 * sigOut).toInt())
        val invTwoSig2 = 1f / (2f * sigOut * sigOut)
        val apron = 2

        Parallel.forChunks(totalTiles, 1) { ts, te ->
            for (t in ts until te) {
                if (cancelled()) throw ProcessingCancelledException()
                val ox0 = (t % tilesX) * tile
                val oy0 = (t / tilesX) * tile
                val ox1 = min(ow, ox0 + tile)
                val oy1 = min(oh, oy0 + tile)
                val tw = ox1 - ox0 + 2 * apron
                val th = oy1 - oy0 + 2 * apron
                val acc = FloatArray(tw * th)
                val wsum = FloatArray(tw * th)
                // Reference-grid region covered by the tile (plus margin).
                val rx0 = crop.left + (ox0 - apron) / sx - 2
                val ry0 = crop.top + (oy0 - apron) / sy - 2
                val rx1 = crop.left + (ox1 + apron) / sx + 2
                val ry1 = crop.top + (oy1 + apron) / sy + 2
                val d = FloatArray(2)
                for (fi in frames.indices) {
                    val f = frames[fi]
                    val field = frameFields[fi]
                    // Input pixels of this frame landing in the region: q = p + d(p) -> p = q - d.
                    var mdx = 0f
                    var mdy = 0f
                    if (field != null) {
                        field.at((rx0 + rx1) / 2, (ry0 + ry1) / 2, d); mdx = d[0]; mdy = d[1]
                    }
                    val qx0 = max(0, floor(rx0 + mdx - 3).toInt())
                    val qy0 = max(0, floor(ry0 + mdy - 3).toInt())
                    val qx1 = min(w - 1, ceil(rx1 + mdx + 3).toInt())
                    val qy1 = min(h - 1, ceil(ry1 + mdy + 3).toInt())
                    for (qy in qy0..qy1) {
                        for (qx in qx0..qx1) {
                            var px = qx.toFloat()
                            var py = qy.toFloat()
                            if (field != null) {
                                field.at(px, py, d)
                                px -= d[0]; py -= d[1]
                            }
                            // Output coordinates (continuous, pixel centres at +0.5).
                            val fx = (px - crop.left + 0.5f) * sx - 0.5f - (ox0 - apron)
                            val fy = (py - crop.top + 0.5f) * sy - 0.5f - (oy0 - apron)
                            if (fx < -rad || fy < -rad || fx > tw + rad || fy > th + rad) continue
                            val value = f.y[qy * w + qx].u8().toFloat()
                            // Robustness: compare with merged neighbourhood range at that position.
                            val mx = px.toInt().coerceIn(1, w - 2)
                            val my = py.toInt().coerceIn(1, h - 2)
                            var lo = 255f
                            var hi = 0f
                            for (j in -1..1) {
                                val row = (my + j) * w
                                for (i in -1..1) {
                                    val m = merged.y.data[row + mx + i]
                                    if (m < lo) lo = m
                                    if (m > hi) hi = m
                                }
                            }
                            val dev = if (value < lo) lo - value else if (value > hi) value - hi else 0f
                            if (dev > 3f * tol) continue
                            val rw = if (dev <= tol) 1f else 1f - (dev - tol) / (2f * tol)
                            val cx = Math.round(fx)
                            val cy = Math.round(fy)
                            for (j in -rad..rad) {
                                val yy = cy + j
                                if (yy < 0 || yy >= th) continue
                                val ddy = yy - fy
                                for (i in -rad..rad) {
                                    val xx = cx + i
                                    if (xx < 0 || xx >= tw) continue
                                    val ddx = xx - fx
                                    val wt = rw * exp(-(ddx * ddx + ddy * ddy) * invTwoSig2)
                                    val ai = yy * tw + xx
                                    acc[ai] += value * wt
                                    wsum[ai] += wt
                                }
                            }
                        }
                    }
                }
                // Normalize, blend with guide where support is weak, then sharpen inside the tile.
                val recon = FloatArray(tw * th)
                var cov = 0L
                for (yy in 0 until th) {
                    val gy = (oy0 - apron + yy).coerceIn(0, oh - 1)
                    for (xx in 0 until tw) {
                        val gx = (ox0 - apron + xx).coerceIn(0, ow - 1)
                        val ai = yy * tw + xx
                        val g = guide.data[gy * ow + gx]
                        val ws = wsum[ai]
                        val conf = min(1f, ws / 1.2f)
                        if (conf > 0.5f) cov++
                        val r = if (ws > 1e-4f) acc[ai] / ws else g
                        recon[ai] = r * conf + g * (1 - conf)
                    }
                }
                covered.addAndGet(cov)
                for (yy in apron until th - apron) {
                    for (xx in apron until tw - apron) {
                        val ai = yy * tw + xx
                        val c = recon[ai]
                        // 3x3 unsharp (compensates splat-kernel blur), with overshoot clamping.
                        var s = 0f
                        var lo = 255f
                        var hi = 0f
                        for (j in -1..1) for (i in -1..1) {
                            val v = recon[ai + j * tw + i]
                            s += v
                            if (v < lo) lo = v
                            if (v > hi) hi = v
                        }
                        val blur = s / 9f
                        var v = c + (if (sharpenOverride >= 0f) sharpenOverride else sharpenAmount) * 2f * (c - blur)
                        if (v < lo - 2f) v = lo - 2f
                        if (v > hi + 2f) v = hi + 2f
                        outY[(oy0 + yy - apron) * ow + (ox0 + xx - apron)] = clampByte(v)
                    }
                }
                progress.onProgress("superres", doneTiles.incrementAndGet().toFloat() / totalTiles)
            }
        }
        // Chroma: Lanczos upscale of the noise-reduced merged chroma.
        val cc = CropRect(crop.left / 2, crop.top / 2, crop.width / 2, crop.height / 2)
        val u = Resample.resampleFloat(merged.u, cc, ow / 2, oh / 2)
        val v = Resample.resampleFloat(merged.v, cc, ow / 2, oh / 2)
        val out = YuvFrame(ow, oh, outY)
        for (i in 0 until (ow / 2) * (oh / 2)) {
            out.u[i] = clampByte(u.data[i]); out.v[i] = clampByte(v.data[i])
        }
        var shift = 0f
        for (f in fields) shift += f.meanMagnitude
        val coverage = covered.get().toFloat() / (ow.toLong() * oh + 1)
        return Result(out, coverage.coerceAtMost(1f), if (fields.isEmpty()) 0f else shift / fields.size)
    }

    /**
     * Single-image enlargement for already captured photos: Lanczos-3 interpolation followed by
     * mild edge-aware detail enhancement. Adds no invented content. Must be labelled "upscaled".
     */
    fun upscaleSingle(src: YuvFrame, crop: CropRect, ow: Int, oh: Int, detail: Float = 0.25f): YuvFrame {
        val up = Resample.resample(src, crop, ow, oh)
        if (detail > 0f) Sharpen.unsharpLuma(up, radius = 1.2f, amount = detail, threshold = 2f)
        return up
    }

}
