package com.ultracamera.imaging

import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Deterministic synthetic scenes and camera simulation for algorithm validation. */
object Synthetic {

    /** Continuous scene luminance (0..255) with edges, fine periodic detail and texture. */
    class Scene(seed: Long = 7) {
        private val rnd = Random(seed)
        private val blobs = Array(40) { floatArrayOf(rnd.nextFloat(), rnd.nextFloat(), 0.02f + rnd.nextFloat() * 0.08f, rnd.nextFloat() * 120f - 60f) }
        private val freqs = Array(6) { floatArrayOf(20f + rnd.nextFloat() * 120f, rnd.nextFloat() * PI.toFloat()) }

        fun luma(x: Float, y: Float): Float {
            var v = 110f
            // Hard edges (rectangles).
            if (x in 0.1f..0.35f && y in 0.15f..0.45f) v += 60f
            if (x in 0.55f..0.9f && y in 0.6f..0.85f) v -= 50f
            // Smooth blobs.
            for (b in blobs) {
                val dx = x - b[0]
                val dy = y - b[1]
                v += b[3] * kotlin.math.exp(-(dx * dx + dy * dy) / (2 * b[2] * b[2]))
            }
            // Fine detail (near Nyquist at low-res) in the right half.
            for (f in freqs) {
                val ph = (x * cos(f[1]) + y * sin(f[1])) * f[0] * 2 * PI.toFloat()
                v += 6f * sin(ph)
            }
            if (x > 0.5f) v += 25f * sin(x * 2f * PI.toFloat() * 170f) * sin(y * 2f * PI.toFloat() * 130f)
            return v.coerceIn(0f, 255f)
        }

        fun chroma(x: Float, y: Float): Pair<Float, Float> =
            (128f + 30f * sin(x * 9f)) to (128f + 25f * cos(y * 7f))
    }

    /** Renders a frame sampling the scene over [0,1]^2 with sub-pixel offset (dx,dy) in output pixels. */
    fun render(scene: Scene, w: Int, h: Int, dx: Float, dy: Float, noise: Float, seed: Long, supersample: Int = 2, gain: Float = 1f): YuvFrame {
        val f = YuvFrame(w, h)
        val rnd = Random(seed)
        for (y in 0 until h) for (x in 0 until w) {
            var acc = 0f
            for (j in 0 until supersample) for (i in 0 until supersample) {
                val sx = (x + (i + 0.5f) / supersample + dx) / w
                val sy = (y + (j + 0.5f) / supersample + dy) / h
                acc += scene.luma(sx, sy)
            }
            val v = acc / (supersample * supersample) * gain + rnd.nextGaussian().toFloat() * noise
            f.y[y * w + x] = clampByte(v)
        }
        for (y in 0 until h / 2) for (x in 0 until w / 2) {
            val (u, v) = scene.chroma((2 * x + 1 + dx) / w, (2 * y + 1 + dy) / h)
            f.u[y * (w / 2) + x] = clampByte(u + rnd.nextGaussian().toFloat() * noise)
            f.v[y * (w / 2) + x] = clampByte(v + rnd.nextGaussian().toFloat() * noise)
        }
        return f
    }

    fun psnr(a: ByteArray, b: ByteArray, w: Int, h: Int, border: Int = 8): Double {
        var se = 0.0
        var n = 0
        for (y in border until h - border) for (x in border until w - border) {
            val d = (a[y * w + x].u8() - b[y * w + x].u8()).toDouble()
            se += d * d; n++
        }
        val mse = se / n
        return 10 * log10(255.0 * 255.0 / mse)
    }

    fun std(a: ByteArray): Double {
        var s = 0.0
        var s2 = 0.0
        for (b in a) { val v = b.u8().toDouble(); s += v; s2 += v * v }
        val m = s / a.size
        return sqrt(s2 / a.size - m * m)
    }
}
