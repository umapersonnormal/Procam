package com.ultracamera.imaging

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * 8-bit planar YUV 4:2:0 image (full-range BT.601, as produced by Android camera ISPs for
 * YUV_420_888). Width and height are always even. Chroma planes are (w/2) x (h/2).
 */
class YuvFrame(
    val width: Int,
    val height: Int,
    val y: ByteArray = ByteArray(width * height),
    val u: ByteArray = ByteArray((width / 2) * (height / 2)),
    val v: ByteArray = ByteArray((width / 2) * (height / 2)),
) {
    init {
        require(width % 2 == 0 && height % 2 == 0) { "YuvFrame dimensions must be even: ${width}x$height" }
        require(y.size >= width * height) { "Y plane too small" }
        require(u.size >= cw * ch && v.size >= cw * ch) { "Chroma plane too small" }
    }

    val cw: Int get() = width / 2
    val ch: Int get() = height / 2

    fun lumaAt(x: Int, yy: Int): Int = y[yy * width + x].toInt() and 0xFF

    fun copy(): YuvFrame = YuvFrame(width, height, y.copyOf(), u.copyOf(), v.copyOf())

    /** Interleaved NV21 (Y + VU) buffer, the format accepted by android.graphics.YuvImage. */
    fun toNv21(): ByteArray {
        val out = ByteArray(width * height * 3 / 2)
        System.arraycopy(y, 0, out, 0, width * height)
        var o = width * height
        val n = cw * ch
        for (i in 0 until n) {
            out[o++] = v[i]
            out[o++] = u[i]
        }
        return out
    }

    /** Megapixels, for display. */
    val megapixels: Double get() = width.toDouble() * height / 1_000_000.0

    companion object {
        fun fromNv21(width: Int, height: Int, nv21: ByteArray): YuvFrame {
            val f = YuvFrame(width, height)
            System.arraycopy(nv21, 0, f.y, 0, width * height)
            var o = width * height
            for (i in 0 until f.cw * f.ch) {
                f.v[i] = nv21[o++]
                f.u[i] = nv21[o++]
            }
            return f
        }
    }
}

/** Single-channel float image. */
class FloatPlane(val width: Int, val height: Int, val data: FloatArray = FloatArray(width * height)) {
    operator fun get(x: Int, y: Int): Float = data[y * width + x]
    operator fun set(x: Int, y: Int, v: Float) { data[y * width + x] = v }

    /** Clamped-to-edge fetch. */
    fun at(x: Int, y: Int): Float {
        val cx = if (x < 0) 0 else if (x >= width) width - 1 else x
        val cy = if (y < 0) 0 else if (y >= height) height - 1 else y
        return data[cy * width + cx]
    }

    /** Bilinear sample with edge clamping. */
    fun sample(x: Float, y: Float): Float {
        val fx = x.coerceIn(0f, (width - 1).toFloat())
        val fy = y.coerceIn(0f, (height - 1).toFloat())
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val ax = fx - x0
        val ay = fy - y0
        val r0 = data[y0 * width + x0] * (1 - ax) + data[y0 * width + x1] * ax
        val r1 = data[y1 * width + x0] * (1 - ax) + data[y1 * width + x1] * ax
        return r0 * (1 - ay) + r1 * ay
    }

    fun copy() = FloatPlane(width, height, data.copyOf())

    companion object {
        fun fromBytes(w: Int, h: Int, src: ByteArray, scale: Float = 1f / 255f): FloatPlane {
            val p = FloatPlane(w, h)
            for (i in 0 until w * h) p.data[i] = (src[i].toInt() and 0xFF) * scale
            return p
        }
    }
}

/** Bilinear sample from an 8-bit plane (returns value in 0..255 as float). */
fun sampleBytes(plane: ByteArray, w: Int, h: Int, x: Float, y: Float): Float {
    val fx = if (x < 0f) 0f else if (x > w - 1) (w - 1).toFloat() else x
    val fy = if (y < 0f) 0f else if (y > h - 1) (h - 1).toFloat() else y
    val x0 = fx.toInt()
    val y0 = fy.toInt()
    val x1 = if (x0 + 1 < w) x0 + 1 else x0
    val y1 = if (y0 + 1 < h) y0 + 1 else y0
    val ax = fx - x0
    val ay = fy - y0
    val p00 = plane[y0 * w + x0].toInt() and 0xFF
    val p01 = plane[y0 * w + x1].toInt() and 0xFF
    val p10 = plane[y1 * w + x0].toInt() and 0xFF
    val p11 = plane[y1 * w + x1].toInt() and 0xFF
    val r0 = p00 + (p01 - p00) * ax
    val r1 = p10 + (p11 - p10) * ax
    return r0 + (r1 - r0) * ay
}

/** Catmull-Rom bicubic sample from an 8-bit plane (0..255 float); preserves fine detail better than bilinear. */
fun sampleBytesCubic(plane: ByteArray, w: Int, h: Int, x: Float, y: Float): Float {
    val fx = if (x < 0f) 0f else if (x > w - 1) (w - 1).toFloat() else x
    val fy = if (y < 0f) 0f else if (y > h - 1) (h - 1).toFloat() else y
    val ix = fx.toInt()
    val iy = fy.toInt()
    if (ix < 1 || iy < 1 || ix >= w - 2 || iy >= h - 2) return sampleBytes(plane, w, h, x, y)
    val tx = fx - ix
    val ty = fy - iy
    val wx0 = ((-0.5f * tx + 1f) * tx - 0.5f) * tx
    val wx1 = (1.5f * tx - 2.5f) * tx * tx + 1f
    val wx2 = ((-1.5f * tx + 2f) * tx + 0.5f) * tx
    val wx3 = (0.5f * tx - 0.5f) * tx * tx
    val wy0 = ((-0.5f * ty + 1f) * ty - 0.5f) * ty
    val wy1 = (1.5f * ty - 2.5f) * ty * ty + 1f
    val wy2 = ((-1.5f * ty + 2f) * ty + 0.5f) * ty
    val wy3 = (0.5f * ty - 0.5f) * ty * ty
    var acc = 0f
    var row = (iy - 1) * w + ix - 1
    for (j in 0..3) {
        val r = plane[row].u8() * wx0 + plane[row + 1].u8() * wx1 + plane[row + 2].u8() * wx2 + plane[row + 3].u8() * wx3
        acc += r * when (j) { 0 -> wy0; 1 -> wy1; 2 -> wy2; else -> wy3 }
        row += w
    }
    return acc
}

fun clampByte(v: Float): Byte {
    val i = (v + 0.5f).toInt()
    return (if (i < 0) 0 else if (i > 255) 255 else i).toByte()
}

fun clampByte(v: Int): Byte = (if (v < 0) 0 else if (v > 255) 255 else v).toByte()

inline fun Byte.u8(): Int = toInt() and 0xFF

/**
 * Small work-stealing-free parallel-for helper built on a shared fixed thread pool.
 * Works identically on the JVM and on Android (ART).
 */
object Parallel {
    @Volatile
    var threads: Int = max(1, Runtime.getRuntime().availableProcessors())
        private set

    private val counter = AtomicInteger()
    private var pool: ExecutorService = newPool(threads)

    private fun newPool(n: Int): ExecutorService = Executors.newFixedThreadPool(n, ThreadFactory { r ->
        Thread(r, "ultra-imaging-${counter.incrementAndGet()}").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    })

    /** Limits worker count (used by the thermal governor to reduce heat). */
    @Synchronized
    fun setMaxThreads(n: Int) {
        val target = n.coerceIn(1, Runtime.getRuntime().availableProcessors())
        if (target == threads) return
        val old = pool
        pool = newPool(target)
        threads = target
        old.shutdown()
    }

    /**
     * Runs [body] for every index in [0, count) split into contiguous chunks.
     * [body] receives (start, endExclusive).
     */
    fun forChunks(count: Int, minChunk: Int = 1, body: (Int, Int) -> Unit) {
        if (count <= 0) return
        val n = threads
        val chunks = min(count, max(1, min(n * 4, count / max(1, minChunk))))
        if (chunks <= 1 || n == 1) {
            body(0, count)
            return
        }
        val size = (count + chunks - 1) / chunks
        val tasks = ArrayList<Callable<Unit>>(chunks)
        var s = 0
        while (s < count) {
            val start = s
            val end = min(count, s + size)
            tasks.add(Callable { body(start, end) })
            s = end
        }
        val futures = pool.invokeAll(tasks)
        for (f in futures) f.get() // re-throws worker exceptions
    }

    /** Parallel loop over rows. */
    fun forRows(height: Int, body: (Int) -> Unit) = forChunks(height, 8) { s, e ->
        for (y in s until e) body(y)
    }
}

/** Progress/cancellation hook passed through long-running algorithms. */
fun interface ProgressListener {
    /** [fraction] in 0..1. */
    fun onProgress(stage: String, fraction: Float)

    companion object {
        val NONE = ProgressListener { _, _ -> }
    }
}

class ProcessingCancelledException : RuntimeException("Processing cancelled")
