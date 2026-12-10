package com.ultracamera.imaging

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Multi-frame RAW (Bayer) stacking. Frames are aligned on a half-resolution luminance proxy and
 * shifted by even integer amounts so the colour filter array phase is preserved; merging is done
 * per 2x2 Bayer quad with a noise-model-based robustness test (variance = S*x + O, the model the
 * camera reports in SENSOR_NOISE_PROFILE). The result is still mosaiced RAW data and can be
 * written to DNG with the original calibration metadata.
 */
class RawStacker(private val robustness: Float = 3f) {

    class RawFrame(val width: Int, val height: Int, val data: ShortArray)

    class Result(val data: ShortArray, val mergedFrames: Float)

    /**
     * @param blackLevel per-CFA-channel black levels (4 entries in quad raster order).
     * @param whiteLevel sensor white level.
     * @param noiseS,noiseO noise model in normalized [0,1] units (Camera2 SENSOR_NOISE_PROFILE);
     *        if unknown pass null and it is estimated.
     */
    fun stack(
        frames: List<RawFrame>,
        referenceIndex: Int,
        blackLevel: IntArray,
        whiteLevel: Int,
        noiseS: Float?,
        noiseO: Float?,
        progress: ProgressListener = ProgressListener.NONE,
    ): Result {
        val ref = frames[referenceIndex]
        val w = ref.width
        val h = ref.height
        val qw = w / 2
        val qh = h / 2
        val range = (whiteLevel - blackLevel.average()).toFloat().coerceAtLeast(1f)
        val refProxy = proxy(ref, blackLevel, range)
        val refPyr = LumaPyramid.build(refProxy, qw - (qw and 1), qh - (qh and 1))
        val sum = FloatArray(w * h)
        val wsum = FloatArray(qw * qh)
        for (i in 0 until w * h) sum[i] = ref.data[i].toInt().and(0xFFFF).toFloat()
        wsum.fill(1f)
        val aligner = Aligner(tileSize = 32)
        val s = noiseS ?: 1e-5f
        val o = noiseO ?: 1e-7f
        var done = 0
        for ((k, alt) in frames.withIndex()) {
            if (k == referenceIndex) continue
            val altProxy = proxy(alt, blackLevel, range)
            val field = aligner.align(refPyr, LumaPyramid.build(altProxy, qw - (qw and 1), qh - (qh and 1)))
            Parallel.forRows(qh) { qy ->
                val d = FloatArray(2)
                for (qx in 0 until qw) {
                    field.at(qx.toFloat(), qy.toFloat(), d)
                    val ax = qx + d[0].roundToInt()
                    val ay = qy + d[1].roundToInt()
                    if (ax < 0 || ay < 0 || ax >= qw || ay >= qh) continue
                    // Quad means (normalized) for the robustness test.
                    var mr = 0f
                    var ma = 0f
                    for (j in 0..1) for (i in 0..1) {
                        mr += ref.data[(2 * qy + j) * w + 2 * qx + i].toInt().and(0xFFFF) - blackLevel[j * 2 + i]
                        ma += alt.data[(2 * ay + j) * w + 2 * ax + i].toInt().and(0xFFFF) - blackLevel[j * 2 + i]
                    }
                    mr /= 4f * range
                    ma /= 4f * range
                    val variance = max(1e-9f, s * max(0f, mr) + o) / 4f
                    val diff = (mr - ma)
                    val q = diff * diff / (robustness * robustness * variance)
                    val wt = if (q >= 1f) 0f else (1f - q)
                    if (wt <= 0f) continue
                    for (j in 0..1) for (i in 0..1) {
                        sum[(2 * qy + j) * w + 2 * qx + i] += alt.data[(2 * ay + j) * w + 2 * ax + i].toInt().and(0xFFFF) * wt
                    }
                    wsum[qy * qw + qx] += wt
                }
            }
            done++
            progress.onProgress("raw-merge", done.toFloat() / (frames.size - 1))
        }
        val out = ShortArray(w * h)
        var totalW = 0.0
        for (qy in 0 until qh) for (qx in 0 until qw) {
            val ws = wsum[qy * qw + qx]
            totalW += ws
            for (j in 0..1) for (i in 0..1) {
                val idx = (2 * qy + j) * w + 2 * qx + i
                out[idx] = min(whiteLevel, (sum[idx] / ws).roundToInt()).toShort()
            }
        }
        // Copy odd edges untouched.
        if (w % 2 == 1) for (y in 0 until h) out[y * w + w - 1] = ref.data[y * w + w - 1]
        if (h % 2 == 1) for (x in 0 until w) out[(h - 1) * w + x] = ref.data[(h - 1) * w + x]
        return Result(out, (totalW / (qw.toDouble() * qh)).toFloat())
    }

    /** Half-resolution, gamma-encoded 8-bit luminance proxy of a Bayer frame (for alignment). */
    private fun proxy(f: RawFrame, black: IntArray, range: Float): ByteArray {
        val qw = f.width / 2 - ((f.width / 2) and 1)
        val qh = f.height / 2 - ((f.height / 2) and 1)
        val out = ByteArray(qw * qh)
        val w = f.width
        Parallel.forRows(qh) { y ->
            for (x in 0 until qw) {
                var s = 0f
                for (j in 0..1) for (i in 0..1) s += (f.data[(2 * y + j) * w + 2 * x + i].toInt().and(0xFFFF) - black[j * 2 + i])
                val lin = (s / (4f * range)).coerceIn(0f, 1f)
                out[y * qw + x] = clampByte(sqrt(lin) * 255f)
            }
        }
        return out
    }
}
