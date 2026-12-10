package com.ultracamera.imaging

import kotlin.math.max
import kotlin.math.min

/**
 * High-precision YUV image (float, 8-bit scale 0..255) produced by multi-frame merges.
 * Keeping the fractional precision matters: merged shadows carry more than 8 bits of
 * information, which we preserve through tone mapping before final quantization.
 */
class YuvF(val width: Int, val height: Int, val y: FloatPlane, val u: FloatPlane, val v: FloatPlane) {
    val cw get() = width / 2
    val ch get() = height / 2

    fun toFrame(): YuvFrame {
        val f = YuvFrame(width, height)
        Parallel.forChunks(width * height, 65536) { s, e ->
            for (i in s until e) f.y[i] = clampByte(y.data[i])
        }
        Parallel.forChunks(cw * ch, 65536) { s, e ->
            for (i in s until e) { f.u[i] = clampByte(u.data[i]); f.v[i] = clampByte(v.data[i]) }
        }
        return f
    }

    companion object {
        fun from(f: YuvFrame) = YuvF(
            f.width, f.height,
            FloatPlane.fromBytes(f.width, f.height, f.y, 1f),
            FloatPlane.fromBytes(f.cw, f.ch, f.u, 1f),
            FloatPlane.fromBytes(f.cw, f.ch, f.v, 1f),
        )
    }
}

/** Result of a burst merge plus per-pixel confidence (number of effectively merged frames). */
class MergeResult(val image: YuvF, val confidence: FloatPlane, val fields: List<MotionField>, val referenceIndex: Int)

/**
 * Robust temporal merge of an aligned burst (multi-frame noise reduction).
 * Each alternate frame is warped onto the reference and blended with a per-pixel weight that
 * falls off when the local difference exceeds what the measured noise can explain, rejecting
 * ghosts from moving objects while averaging static content.
 */
class BurstMerger(
    private val aligner: Aligner = Aligner(),
    /** Larger = more aggressive merging (more NR, higher ghost risk). */
    private val robustness: Float = 2.5f,
) {

    /** Chooses the sharpest of the first frames as reference (minimizes shutter-press blur). */
    fun pickReference(frames: List<YuvFrame>, candidates: Int = 3): Int {
        var best = 0
        var bestS = -1.0
        for (i in 0 until min(candidates, frames.size)) {
            val s = Stats.sharpness(frames[i].y, frames[i].width, frames[i].height)
            if (s > bestS) { bestS = s; best = i }
        }
        return best
    }

    fun merge(
        frames: List<YuvFrame>,
        referenceIndex: Int = pickReference(frames),
        globalOnly: Boolean = false,
        plainAverage: Boolean = false,
        progress: ProgressListener = ProgressListener.NONE,
        cancelled: () -> Boolean = { false },
    ): MergeResult {
        require(frames.isNotEmpty())
        val ref = frames[referenceIndex]
        val w = ref.width
        val h = ref.height
        val cw = ref.cw
        val ch = ref.ch
        val sigma = Stats.estimateNoiseSigma(ref.y, w, h)
        val sigmaC = max(0.7f, sigma * 0.7f)
        val sumY = FloatArray(w * h)
        val wY = FloatArray(w * h)
        val sumU = FloatArray(cw * ch)
        val sumV = FloatArray(cw * ch)
        val wC = FloatArray(cw * ch)
        // Reference contributes with weight 1 everywhere.
        Parallel.forChunks(w * h, 65536) { s, e -> for (i in s until e) { sumY[i] = ref.y[i].u8().toFloat(); wY[i] = 1f } }
        Parallel.forChunks(cw * ch, 65536) { s, e ->
            for (i in s until e) { sumU[i] = ref.u[i].u8().toFloat(); sumV[i] = ref.v[i].u8().toFloat(); wC[i] = 1f }
        }
        val fields = ArrayList<MotionField>()
        if (frames.size == 1) {
            return MergeResult(YuvF.from(ref), FloatPlane(w, h, wY), fields, referenceIndex)
        }
        val refPyr = LumaPyramid.build(ref.y, w, h)
        val thr = robustness * sigma
        val inv = 1f / (thr * thr)
        val weight = ByteArray(w * h)
        var done = 0
        for ((idx, alt) in frames.withIndex()) {
            if (idx == referenceIndex) continue
            if (cancelled()) throw ProcessingCancelledException()
            progress.onProgress("align", done.toFloat() / (frames.size - 1))
            val altPyr = LumaPyramid.build(alt.y, w, h)
            val field = aligner.align(refPyr, altPyr, globalOnly)
            fields.add(field)
            val warped = Aligner.warp(alt, field)
            if (plainAverage) {
                Parallel.forChunks(w * h, 65536) { s, e -> for (i in s until e) { sumY[i] += warped.y[i].u8(); wY[i] += 1f } }
                Parallel.forChunks(cw * ch, 65536) { s, e ->
                    for (i in s until e) { sumU[i] += warped.u[i].u8(); sumV[i] += warped.v[i].u8(); wC[i] += 1f }
                }
            } else {
                // Luma weights from 3x3-mean differences (noise-robust motion test).
                Parallel.forRows(h) { y ->
                    for (x in 0 until w) {
                        val i = y * w + x
                        val d = (mean3(ref.y, w, h, x, y) - mean3(warped.y, w, h, x, y))
                        val q = d * d * inv
                        val wt = if (q >= 4f) 0f else (1f - q * 0.25f).let { it * it }
                        weight[i] = (wt * 255f + 0.5f).toInt().toByte()
                        sumY[i] += warped.y[i].u8() * wt
                        wY[i] += wt
                    }
                }
                // Chroma: min of the 2x2 luma weights + chroma consistency test.
                val invC = 1f / (robustness * robustness * sigmaC * sigmaC * 4f)
                Parallel.forRows(ch) { y ->
                    for (x in 0 until cw) {
                        val i0 = (2 * y) * w + 2 * x
                        val lw = min(min(weight[i0].u8(), weight[i0 + 1].u8()), min(weight[i0 + w].u8(), weight[i0 + w + 1].u8())) / 255f
                        val ci = y * cw + x
                        val du = ref.u[ci].u8() - warped.u[ci].u8()
                        val dv = ref.v[ci].u8() - warped.v[ci].u8()
                        val q = (du * du + dv * dv) * invC
                        val cwt = lw * if (q >= 4f) 0f else (1f - q * 0.25f)
                        sumU[ci] += warped.u[ci].u8() * cwt
                        sumV[ci] += warped.v[ci].u8() * cwt
                        wC[ci] += cwt
                    }
                }
            }
            done++
        }
        progress.onProgress("merge", 1f)
        val out = YuvF(w, h, FloatPlane(w, h), FloatPlane(cw, ch), FloatPlane(cw, ch))
        Parallel.forChunks(w * h, 65536) { s, e -> for (i in s until e) out.y.data[i] = sumY[i] / wY[i] }
        Parallel.forChunks(cw * ch, 65536) { s, e ->
            for (i in s until e) { out.u.data[i] = sumU[i] / wC[i]; out.v.data[i] = sumV[i] / wC[i] }
        }
        return MergeResult(out, FloatPlane(w, h, wY), fields, referenceIndex)
    }

    private fun mean3(p: ByteArray, w: Int, h: Int, x: Int, y: Int): Float {
        if (x < 1 || y < 1 || x >= w - 1 || y >= h - 1) return p[y * w + x].u8().toFloat()
        var i = (y - 1) * w + x - 1
        var s = p[i].u8() + p[i + 1].u8() + p[i + 2].u8()
        i += w
        s += p[i].u8() + p[i + 1].u8() + p[i + 2].u8()
        i += w
        s += p[i].u8() + p[i + 1].u8() + p[i + 2].u8()
        return s / 9f
    }

    /**
     * "Light trails" merge: per-pixel maximum of luma across aligned frames (lighten blend),
     * used by the long-exposure mode for moving light sources.
     */
    fun lightenMerge(frames: List<YuvFrame>, alignFrames: Boolean): YuvFrame {
        val ref = frames[0]
        val w = ref.width
        val h = ref.height
        val out = ref.copy()
        val refPyr = if (alignFrames) LumaPyramid.build(ref.y, w, h) else null
        for (i in 1 until frames.size) {
            val alt = if (refPyr != null) {
                Aligner.warp(frames[i], aligner.align(refPyr, LumaPyramid.build(frames[i].y, w, h), globalOnly = true))
            } else frames[i]
            Parallel.forRows(ref.ch) { cy ->
                for (cx in 0 until ref.cw) {
                    val ci = cy * ref.cw + cx
                    var chromaFromAlt = false
                    for (j in 0..1) for (k in 0..1) {
                        val p = (2 * cy + j) * w + 2 * cx + k
                        if (alt.y[p].u8() > out.y[p].u8()) {
                            out.y[p] = alt.y[p]
                            chromaFromAlt = true
                        }
                    }
                    if (chromaFromAlt) { out.u[ci] = alt.u[ci]; out.v[ci] = alt.v[ci] }
                }
            }
        }
        return out
    }
}
