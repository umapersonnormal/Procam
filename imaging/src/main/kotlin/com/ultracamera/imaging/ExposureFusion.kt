package com.ultracamera.imaging

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * HDR by exposure fusion (Mertens, Kautz & Van Reeth, 2007), implemented on YUV with
 * Laplacian-pyramid blending and motion-aware de-ghosting against the reference exposure.
 * Produces natural-looking results without an intermediate radiance map or aggressive
 * tone mapping, which avoids the typical "HDR look".
 */
class ExposureFusion(
    private val contrastPow: Float = 1f,
    private val saturationPow: Float = 1f,
    private val exposurePow: Float = 1f,
    private val exposureSigma: Float = 0.2f,
) {

    /**
     * @param frames exposures already aligned to the reference grid.
     * @param referenceIndex index of the "normal" exposure used for de-ghosting.
     */
    fun fuse(frames: List<YuvFrame>, referenceIndex: Int, progress: ProgressListener = ProgressListener.NONE): YuvF {
        val w = frames[0].width
        val h = frames[0].height
        val cw = w / 2
        val ch = h / 2
        val n = frames.size
        // 1) Weight maps at chroma (half) resolution.
        val weights = Array(n) { FloatArray(cw * ch) }
        val ref = frames[referenceIndex]
        val refHist = Stats.histogram(ref.y, w, h, 4)
        for (k in 0 until n) {
            val f = frames[k]
            val lumaHalf = Filters.downsampleBytes(f.y, w, h, 2)
            val lap = Filters.laplacianAbs(lumaHalf)
            val lut = if (k != referenceIndex) Stats.histogramMatchLut(Stats.histogram(f.y, w, h, 4), refHist) else null
            val wk = weights[k]
            Parallel.forRows(ch) { y ->
                for (x in 0 until cw) {
                    val i = y * cw + x
                    val l = lumaHalf.data[i]
                    val c = lap.data[i] * 4f + 0.003f
                    val du = (f.u[i].u8() - 128) / 128f
                    val dv = (f.v[i].u8() - 128) / 128f
                    val s = sqrt(du * du + dv * dv) + 0.02f
                    val d = l - 0.5f
                    val e = exp(-d * d / (2 * exposureSigma * exposureSigma)) + 1e-4f
                    var wt = pow(c, contrastPow) * pow(s, saturationPow) * pow(e, exposurePow)
                    if (lut != null) {
                        // De-ghost: compare exposure-normalized luma against the reference.
                        val li = 2 * y * w + 2 * x
                        val rl = ref.y[li].u8()
                        if (rl in 12..243) {
                            val ml = lut[f.y[li].u8()]
                            val diff = abs(ml - rl) / 28f
                            wt *= exp(-diff * diff)
                        }
                    }
                    wk[i] = wt
                }
            }
            progress.onProgress("weights", (k + 1f) / (2 * n))
        }
        // Normalize.
        Parallel.forChunks(cw * ch, 65536) { s, e ->
            for (i in s until e) {
                var sum = 0f
                for (k in 0 until n) sum += weights[k][i]
                if (sum < 1e-12f) {
                    for (k in 0 until n) weights[k][i] = if (k == referenceIndex) 1f else 0f
                } else for (k in 0 until n) weights[k][i] /= sum
            }
        }
        // 2) Pyramid blending.
        val levelsY = levelsFor(w, h)
        var accY: List<FloatPlane>? = null
        var accU: List<FloatPlane>? = null
        var accV: List<FloatPlane>? = null
        for (k in 0 until n) {
            val f = frames[k]
            val wg = gaussianPyramid(FloatPlane(cw, ch, weights[k]), levelsY - 1)
            // Luma: level 0 is full resolution, weights upsampled from half-res level 0.
            val ly = laplacianPyramid(FloatPlane.fromBytes(w, h, f.y, 1f), levelsY)
            val wy = ArrayList<FloatPlane>(levelsY)
            wy.add(Filters.resizeBilinear(wg[0], w, h))
            for (l in 1 until levelsY) wy.add(wg[l - 1])
            accY = accumulate(accY, ly, wy)
            val lu = laplacianPyramid(FloatPlane.fromBytes(cw, ch, f.u, 1f), levelsY - 1)
            val lv = laplacianPyramid(FloatPlane.fromBytes(cw, ch, f.v, 1f), levelsY - 1)
            accU = accumulate(accU, lu, wg)
            accV = accumulate(accV, lv, wg)
            progress.onProgress("blend", 0.5f + (k + 1f) / (2 * n))
        }
        return YuvF(w, h, collapse(accY!!), collapse(accU!!), collapse(accV!!))
    }

    private fun pow(b: Float, e: Float): Float = if (e == 1f) b else Math.pow(b.toDouble(), e.toDouble()).toFloat()

    private fun levelsFor(w: Int, h: Int): Int {
        var l = 1
        var m = min(w, h)
        while (m > 24 && l < 9) { m /= 2; l++ }
        return l
    }

    private fun gaussianPyramid(src: FloatPlane, levels: Int): List<FloatPlane> {
        val out = ArrayList<FloatPlane>(levels)
        var cur = src
        out.add(cur)
        for (i in 1 until levels) { cur = Filters.downsample2(cur); out.add(cur) }
        return out
    }

    private fun laplacianPyramid(src: FloatPlane, levels: Int): List<FloatPlane> {
        val g = gaussianPyramid(src, levels)
        val out = ArrayList<FloatPlane>(levels)
        for (l in 0 until levels - 1) {
            val up = Filters.resizeBilinear(g[l + 1], g[l].width, g[l].height)
            val d = FloatPlane(g[l].width, g[l].height)
            for (i in d.data.indices) d.data[i] = g[l].data[i] - up.data[i]
            out.add(d)
        }
        out.add(g[levels - 1])
        return out
    }

    private fun accumulate(acc: List<FloatPlane>?, lap: List<FloatPlane>, w: List<FloatPlane>): List<FloatPlane> {
        val res = acc ?: lap.map { FloatPlane(it.width, it.height) }
        for (l in lap.indices) {
            val a = res[l].data
            val b = lap[l].data
            val wt = w[l]
            if (wt.width == lap[l].width && wt.height == lap[l].height) {
                val wd = wt.data
                Parallel.forChunks(a.size, 65536) { s, e -> for (i in s until e) a[i] += b[i] * wd[i] }
            } else {
                val r = Filters.resizeBilinear(wt, lap[l].width, lap[l].height).data
                Parallel.forChunks(a.size, 65536) { s, e -> for (i in s until e) a[i] += b[i] * r[i] }
            }
        }
        return res
    }

    private fun collapse(lap: List<FloatPlane>): FloatPlane {
        var cur = lap.last()
        for (l in lap.size - 2 downTo 0) {
            val up = Filters.resizeBilinear(cur, lap[l].width, lap[l].height)
            val d = lap[l].data
            for (i in up.data.indices) up.data[i] += d[i]
            cur = up
        }
        // Clamp to the valid range.
        for (i in cur.data.indices) cur.data[i] = max(0f, min(255f, cur.data[i]))
        return cur
    }
}
