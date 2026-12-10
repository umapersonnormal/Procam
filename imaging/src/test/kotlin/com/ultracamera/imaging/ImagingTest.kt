package com.ultracamera.imaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

class ImagingTest {

    private val scene = Synthetic.Scene()

    @Test
    fun alignerRecoversSubPixelShifts() {
        val w = 640
        val h = 480
        val ref = Synthetic.render(scene, w, h, 0f, 0f, 1.5f, 1)
        val refPyr = LumaPyramid.build(ref.y, w, h)
        val aligner = Aligner()
        val shifts = listOf(3.25f to -1.5f, -7.6f to 4.3f, 12.4f to 9.8f, 0.5f to 0.25f)
        for ((i, s) in shifts.withIndex()) {
            val alt = Synthetic.render(scene, w, h, s.first, s.second, 1.5f, 10L + i)
            val field = aligner.align(refPyr, LumaPyramid.build(alt.y, w, h))
            // alt(x) = scene(x + s)  =>  ref(p) matches alt(p - s)
            val ex = -s.first
            val ey = -s.second
            println("shift $s -> median (${field.medianDx}, ${field.medianDy})")
            assertEquals(ex, field.medianDx, 0.3f)
            assertEquals(ey, field.medianDy, 0.3f)
        }
    }

    @Test
    fun burstMergeReducesNoise() {
        val w = 512
        val h = 384
        val clean = Synthetic.render(scene, w, h, 0f, 0f, 0f, 1)
        val rnd = Random(3)
        val frames = (0 until 8).map {
            val dx = if (it == 0) 0f else rnd.nextFloat() * 6 - 3
            val dy = if (it == 0) 0f else rnd.nextFloat() * 6 - 3
            Synthetic.render(scene, w, h, dx, dy, 8f, 100L + it)
        }
        val r = BurstMerger().merge(frames, referenceIndex = 0)
        val merged = r.image.toFrame()
        val p1 = Synthetic.psnr(frames[0].y, clean.y, w, h)
        val p8 = Synthetic.psnr(merged.y, clean.y, w, h)
        println("MFNR PSNR single=%.2f merged=%.2f".format(p1, p8))
        assertTrue("merge should improve PSNR by >4dB", p8 > p1 + 4.0)
    }

    @Test
    fun mergeRejectsMovingObject() {
        val w = 320
        val h = 240
        val frames = (0 until 5).map { Synthetic.render(scene, w, h, 0f, 0f, 2f, 50L + it) }
        // Paint a bright moving square in alternate frames only.
        for (k in 1 until frames.size) {
            val x0 = 40 + k * 30
            for (y in 100 until 140) for (x in x0 until x0 + 30) frames[k].y[y * w + x] = 250.toByte()
        }
        val merged = BurstMerger().merge(frames, referenceIndex = 0).image.toFrame()
        var ghost = 0f
        var n = 0
        for (y in 105 until 135) for (x in 75 until 190) {
            ghost += abs(merged.y[y * w + x].u8() - frames[0].y[y * w + x].u8()); n++
        }
        println("ghost residual mean abs diff = ${ghost / n}")
        assertTrue("moving object must be rejected", ghost / n < 12f)
    }

    @Test
    fun superResolutionBeatsSingleFrameUpscale() {
        val lw = 240
        val lh = 180
        val scale = 2
        val gt = Synthetic.render(scene, lw * scale, lh * scale, 0f, 0f, 0f, 1, supersample = 2)
        val rnd = Random(11)
        val frames = (0 until 10).map {
            val dx = if (it == 0) 0f else rnd.nextFloat() * 4 - 2
            val dy = if (it == 0) 0f else rnd.nextFloat() * 4 - 2
            Synthetic.render(scene, lw, lh, dx, dy, 2f, 300L + it, supersample = 4)
        }
        val crop = CropRect(0, 0, lw, lh)
        val single = Resample.resample(frames[0], crop, lw * scale, lh * scale)
        val merger = BurstMerger()
        val r = merger.merge(frames, referenceIndex = 0)
        val mergedUp = Resample.resample(r.image.toFrame(), crop, lw * scale, lh * scale)
        val sr = SuperResolution().reconstruct(frames, 0, r.image, r.fields, crop, lw * scale, lh * scale)
        val pS = Synthetic.psnr(single.y, gt.y, lw * scale, lh * scale, 12)
        val pM = Synthetic.psnr(mergedUp.y, gt.y, lw * scale, lh * scale, 12)
        val pSR = Synthetic.psnr(sr.frame.y, gt.y, lw * scale, lh * scale, 12)
        println("SR PSNR: lanczos(single)=%.2f lanczos(merged)=%.2f SR=%.2f coverage=%.2f".format(pS, pM, pSR, sr.coverage))
        assertTrue("SR must beat single-frame Lanczos", pSR > pS + 1.0)
        assertTrue("SR must beat merged Lanczos", pSR > pM)
    }

    @Test
    fun exposureFusionRecoversHighlightsAndShadows() {
        val w = 320
        val h = 240
        // EV0 clips highlights, EV-2 keeps highlights, EV+1 lifts shadows.
        val ev0 = Synthetic.render(scene, w, h, 0f, 0f, 1f, 1, gain = 1.6f)
        val evm = Synthetic.render(scene, w, h, 1.2f, -0.6f, 1f, 2, gain = 0.6f)
        val evp = Synthetic.render(scene, w, h, -0.8f, 0.9f, 1f, 3, gain = 2.6f)
        val out = Pipelines.hdr(listOf(evm, ev0, evp), 1, FinishOptions())
        val clipRef = Stats.clippedFractionHigh(Stats.histogram(ev0.y, w, h), 250)
        val clipOut = Stats.clippedFractionHigh(Stats.histogram(out.frame.y, w, h), 250)
        println("HDR clipped: ref=%.3f fused=%.3f".format(clipRef, clipOut))
        assertTrue(clipOut < clipRef * 0.5f)
    }

    @Test
    fun nightPipelineBrightensAndDenoises() {
        val w = 320
        val h = 240
        val frames = (0 until 6).map { Synthetic.render(scene, w, h, it * 0.7f, it * -0.4f, 6f, 70L + it, gain = 0.3f) }
        val out = Pipelines.night(frames, FinishOptions())
        val inMean = Stats.mean(Stats.histogram(frames[0].y, w, h))
        val outMean = Stats.mean(Stats.histogram(out.frame.y, w, h))
        println("night mean in=%.1f out=%.1f notes=${out.notes}".format(inMean, outMean))
        assertTrue(outMean > inMean * 1.5f)
    }

    @Test
    fun panoramaStitchesOverlappingFrames() {
        val big = Synthetic.render(scene, 1200, 300, 0f, 0f, 0f, 1)
        val fw = 400
        val step = 250
        val frames = (0 until 4).map { k -> Resample.crop(big, CropRect(k * step, 0, fw, 300)) }
        val out = PanoramaStitcher().stitch(frames, focalPx = 100000f, predictedShiftsPx = floatArrayOf(0f, 250f, 250f, 250f))
        println("panorama size ${out.frame.width}x${out.frame.height}")
        assertTrue(abs(out.frame.width - (3 * step + fw)) < 20)
        // Seam check: stitched content should match the source.
        val p = Synthetic.psnr(Resample.crop(out.frame, CropRect(0, 0, 1100, 296)).y, Resample.crop(big, CropRect(0, 0, 1100, 296)).y, 1100, 296)
        println("panorama PSNR vs source %.1f".format(p))
        assertTrue(p > 30)
    }

    @Test
    fun rawStackReducesNoise() {
        val w = 256
        val h = 192
        val rnd = Random(5)
        val black = intArrayOf(64, 64, 64, 64)
        val white = 1023
        val clean = ShortArray(w * h) { i -> (64 + 300 + 200 * kotlin.math.sin((i % w) * 0.05)).toInt().toShort() }
        val frames = (0 until 6).map {
            RawStacker.RawFrame(w, h, ShortArray(w * h) { i -> (clean[i] + rnd.nextGaussian() * 20).toInt().coerceIn(0, white).toShort() })
        }
        val r = RawStacker().stack(frames, 0, black, white, 4e-4f, 4e-4f)
        fun err(a: ShortArray): Double { var s = 0.0; for (i in a.indices) { val d = (a[i] - clean[i]).toDouble(); s += d * d }; return kotlin.math.sqrt(s / a.size) }
        println("RAW RMSE single=%.2f stacked=%.2f merged=%.2f".format(err(frames[0].data), err(r.data), r.mergedFrames))
        assertTrue(err(r.data) < err(frames[0].data) * 0.6)
    }

    @Test
    fun resampleAndRotateAreConsistent() {
        val f = Synthetic.render(scene, 200, 120, 0f, 0f, 0f, 1)
        val r = Resample.rotate(Resample.rotate(f, 90), 270)
        assertTrue(f.y.contentEquals(r.y))
        val same = Resample.resample(f, CropRect(0, 0, 200, 120), 200, 120)
        assertTrue(Synthetic.psnr(same.y, f.y, 200, 120) > 45)
        val nv = f.toNv21()
        assertTrue(YuvFrame.fromNv21(200, 120, nv).u.contentEquals(f.u))
    }

    @Test
    fun profilesAndEnhancerRun() {
        for (p in ColorProfile.entries) {
            val f = Synthetic.render(scene, 160, 120, 0f, 0f, 3f, 1)
            val out = Pipelines.single(f, FinishOptions(profile = p, aiStrength = 0.6f, scene = SceneType.LANDSCAPE))
            assertEquals(160, out.frame.width)
        }
        val f = Synthetic.render(scene, 160, 120, 0f, 0f, 3f, 1)
        val mask = FloatPlane(40, 30).also { m -> for (y in 8 until 22) for (x in 12 until 28) m[x, y] = 1f }
        val b = Bokeh.render(f, mask, 0.8f)
        assertTrue(Synthetic.std(b.y) <= Synthetic.std(f.y) + 1)
    }
}
