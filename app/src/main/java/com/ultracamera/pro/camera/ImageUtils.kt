package com.ultracamera.pro.camera

import android.graphics.ImageFormat
import android.media.Image
import com.ultracamera.imaging.YuvFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Copies camera [Image]s into heap structures so the hardware buffers can be released at once. */
object ImageUtils {

    /** YUV_420_888 -> planar [YuvFrame] (handles any row/pixel stride, crops to even size). */
    fun yuvToFrame(image: Image): YuvFrame {
        require(image.format == ImageFormat.YUV_420_888) { "Not YUV_420_888: ${image.format}" }
        val w = image.width and 1.inv()
        val h = image.height and 1.inv()
        val out = YuvFrame(w, h)
        val planes = image.planes
        copyPlane(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride, w, h, out.y)
        copyPlane(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride, w / 2, h / 2, out.u)
        copyPlane(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride, w / 2, h / 2, out.v)
        return out
    }

    private fun copyPlane(buf: ByteBuffer, rowStride: Int, pixelStride: Int, w: Int, h: Int, dst: ByteArray) {
        val b = buf.duplicate()
        b.rewind()
        if (pixelStride == 1) {
            if (rowStride == w) {
                b.get(dst, 0, w * h)
            } else {
                for (y in 0 until h) {
                    b.position(y * rowStride)
                    b.get(dst, y * w, w)
                }
            }
        } else {
            val row = ByteArray(rowStride)
            for (y in 0 until h) {
                b.position(y * rowStride)
                val len = minOf(rowStride, b.remaining())
                b.get(row, 0, len)
                var o = y * w
                var i = 0
                for (x in 0 until w) {
                    dst[o++] = row[i]
                    i += pixelStride
                }
            }
        }
    }

    /** RAW_SENSOR -> tightly packed 16-bit samples. */
    fun rawToShorts(image: Image): ShortArray {
        val w = image.width
        val h = image.height
        val plane = image.planes[0]
        val buf = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
        val rowStride = plane.rowStride
        val out = ShortArray(w * h)
        val sb = buf.asShortBuffer()
        if (rowStride == w * 2) {
            sb.rewind()
            sb.get(out, 0, w * h)
        } else {
            for (y in 0 until h) {
                sb.position(y * rowStride / 2)
                sb.get(out, y * w, w)
            }
        }
        return out
    }

    fun shortsToByteBuffer(data: ShortArray): ByteBuffer {
        val bb = ByteBuffer.allocateDirect(data.size * 2).order(ByteOrder.nativeOrder())
        bb.asShortBuffer().put(data)
        bb.rewind()
        return bb
    }

    fun jpegBytes(image: Image): ByteArray {
        val b = image.planes[0].buffer.duplicate()
        b.rewind()
        val out = ByteArray(b.remaining())
        b.get(out)
        return out
    }
}
