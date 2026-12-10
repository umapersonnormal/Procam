package com.ultracamera.pro.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import com.ultracamera.pro.camera.Metering
import com.ultracamera.pro.capture.SceneStats
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Periodically samples the live preview (GPU readback of a small bitmap) to compute the RGB/luma
 * histogram, zebra (clipping) and focus-peaking overlays, metering for the semi-auto exposure
 * loop, and scene statistics for Auto decisions. Runs at ~8 Hz off the UI thread.
 */
class PreviewAnalyzer(
    private val texture: TextureView,
    private val onResult: (Result) -> Unit,
) {
    class Result(
        val histY: IntArray, val histR: IntArray, val histG: IntArray, val histB: IntArray,
        val zebra: Bitmap?, val peaking: Bitmap?, val meteredLuma: Float, val stats: SceneStats,
    )

    var zebraEnabled = true
    var zebraThreshold = 250
    var peakingEnabled = false
    var metering = Metering.MATRIX
    var meterPoint: Pair<Float, Float>? = null

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "preview-analyzer").apply { priority = Thread.MIN_PRIORITY } }
    private val busy = AtomicBoolean(false)
    private var running = false
    private var grab: Bitmap? = null
    private val w = 180
    private val h = 240

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            if (texture.isAvailable && !busy.get()) {
                val b = grab ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { grab = it }
                try {
                    texture.getBitmap(b)
                    busy.set(true)
                    val px = IntArray(w * h)
                    b.getPixels(px, 0, w, 0, 0, w, h)
                    worker.execute { analyze(px) }
                } catch (_: Exception) {
                }
            }
            main.postDelayed(this, 125)
        }
    }

    fun start() { if (!running) { running = true; main.post(tick) } }
    fun stop() { running = false; main.removeCallbacks(tick) }
    fun release() { stop(); worker.shutdown() }

    private fun analyze(px: IntArray) {
        try {
            val hy = IntArray(256)
            val hr = IntArray(256)
            val hg = IntArray(256)
            val hb = IntArray(256)
            val luma = IntArray(px.size)
            for (i in px.indices) {
                val p = px[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val y = (306 * r + 601 * g + 117 * b) shr 10
                luma[i] = y
                hy[y]++; hr[r]++; hg[g]++; hb[b]++
            }
            // Metering.
            var sum = 0f
            var wsum = 0f
            val mp = meterPoint
            val cx = (mp?.first ?: 0.5f) * w
            val cy = (mp?.second ?: 0.5f) * h
            for (y in 0 until h) for (x in 0 until w) {
                val wt = when (metering) {
                    Metering.MATRIX -> 1f
                    Metering.CENTER -> {
                        val dx = (x - cx) / w
                        val dy = (y - cy) / h
                        1f / (1f + 12f * (dx * dx + dy * dy))
                    }
                    Metering.SPOT -> if (abs(x - cx) < w * 0.05f && abs(y - cy) < h * 0.05f) 1f else 0f
                }
                if (wt > 0f) { sum += luma[y * w + x] * wt; wsum += wt }
            }
            val metered = if (wsum > 0f) sum / wsum else 118f
            // Zebra stripes over clipped highlights.
            var zebra: Bitmap? = null
            if (zebraEnabled) {
                val zp = IntArray(px.size)
                var any = false
                for (y in 0 until h) for (x in 0 until w) {
                    val i = y * w + x
                    val p = px[i]
                    val mx = maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
                    if (mx >= zebraThreshold && ((x + y) / 3) % 2 == 0) { zp[i] = 0xB0FF2020.toInt(); any = true }
                }
                if (any) zebra = Bitmap.createBitmap(zp, w, h, Bitmap.Config.ARGB_8888)
            }
            // Focus peaking: strong local gradients.
            var peaking: Bitmap? = null
            if (peakingEnabled) {
                val pp = IntArray(px.size)
                var any = false
                for (y in 1 until h - 1) for (x in 1 until w - 1) {
                    val i = y * w + x
                    val gx = luma[i + 1] - luma[i - 1]
                    val gy = luma[i + w] - luma[i - w]
                    if (abs(gx) + abs(gy) > 70) { pp[i] = 0xE000E5FF.toInt(); any = true }
                }
                if (any) peaking = Bitmap.createBitmap(pp, w, h, Bitmap.Config.ARGB_8888)
            }
            val total = px.size.toFloat()
            var hi = 0
            for (i in 250..255) hi += hy[i]
            var lo = 0
            for (i in 0..5) lo += hy[i]
            val stats = SceneStats(hi / total, lo / total, hy.indices.sumOf { it * hy[it] } / total)
            val res = Result(hy, hr, hg, hb, zebra, peaking, metered, stats)
            main.post { onResult(res) }
        } finally {
            busy.set(false)
        }
    }
}
