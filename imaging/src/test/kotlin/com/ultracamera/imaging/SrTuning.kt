package com.ultracamera.imaging
import org.junit.Test
import java.util.Random
class SrTuning {
    @Test fun grid() {
        if (System.getenv("SR_TUNE") == null) return
        val scene = Synthetic.Scene()
        val lw = 240; val lh = 180; val scale = 2
        val gt = Synthetic.render(scene, lw * scale, lh * scale, 0f, 0f, 0f, 1, supersample = 2)
        val rnd = Random(11)
        val frames = (0 until 10).map {
            val dx = if (it == 0) 0f else rnd.nextFloat() * 4 - 2
            val dy = if (it == 0) 0f else rnd.nextFloat() * 4 - 2
            Synthetic.render(scene, lw, lh, dx, dy, 2f, 300L + it, supersample = 4)
        }
        val crop = CropRect(0, 0, lw, lh)
        val r = BurstMerger().merge(frames, referenceIndex = 0)
        val single = Resample.resample(frames[0], crop, lw * scale, lh * scale)
        println("single %.2f".format(Synthetic.psnr(single.y, gt.y, lw*scale, lh*scale, 12)))
        for (sig in listOf(0.2f, 0.25f, 0.3f, 0.35f, 0.42f)) for (sh in listOf(0f, 0.35f, 0.7f, 1.0f, 1.5f)) {
            val sr = SuperResolution(kernelSigma = sig, sharpenOverride = sh).reconstruct(frames, 0, r.image, r.fields, crop, lw * scale, lh * scale)
            println("sig=$sig sh=$sh psnr=%.2f cov=%.2f".format(Synthetic.psnr(sr.frame.y, gt.y, lw*scale, lh*scale, 12), sr.coverage))
        }
    }
}
