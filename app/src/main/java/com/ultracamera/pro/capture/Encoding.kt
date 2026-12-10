package com.ultracamera.pro.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Build
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import androidx.heifwriter.HeifWriter
import com.ultracamera.imaging.ColorConvert
import com.ultracamera.imaging.Parallel
import com.ultracamera.imaging.YuvFrame
import com.ultracamera.imaging.clampByte
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Photographic metadata written into EXIF of processed images. */
data class PhotoMeta(
    val make: String = Build.MANUFACTURER,
    val model: String = Build.MODEL,
    val date: Date = Date(),
    val exposureNs: Long? = null,
    val iso: Int? = null,
    val fNumber: Float? = null,
    val focalMm: Float? = null,
    val focal35: Int? = null,
    val flashFired: Boolean = false,
    val manualWb: Boolean = false,
    val manualExposure: Boolean = false,
    val description: String = "",
    val software: String = "Ultra Camera Pro 8K",
    val lensModel: String? = null,
    /** EXIF orientation of the pixel data (1 = already upright). */
    val orientation: Int = ExifInterface.ORIENTATION_NORMAL,
)

object Encoding {
    private const val TAG = "Encoding"

    fun yuvToJpeg(frame: YuvFrame, quality: Int): ByteArray {
        val nv21 = frame.toNv21()
        val img = YuvImage(nv21, ImageFormat.NV21, frame.width, frame.height, null)
        val out = ByteArrayOutputStream(frame.width * frame.height / 2)
        img.compressToJpeg(Rect(0, 0, frame.width, frame.height), quality, out)
        return out.toByteArray()
    }

    fun yuvToBitmap(frame: YuvFrame): Bitmap {
        val bmp = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
        val strip = 128
        Parallel.forChunks((frame.height + strip - 1) / strip, 1) { s, e ->
            val buf = IntArray(frame.width * strip)
            for (k in s until e) {
                val y0 = k * strip
                val y1 = minOf(frame.height, y0 + strip)
                ColorConvert.rowsToArgb(frame, y0, y1, buf)
                synchronized(bmp) { bmp.setPixels(buf, 0, frame.width, 0, y0, frame.width, y1 - y0) }
            }
        }
        return bmp
    }

    fun bitmapToYuv(bmp: Bitmap): YuvFrame {
        val w = bmp.width and 1.inv()
        val h = bmp.height and 1.inv()
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        return ColorConvert.argbToYuv(px, w, h)
    }

    /** Encodes a frame in the requested container into [file]. */
    fun encodeToFile(frame: YuvFrame, format: com.ultracamera.pro.settings.OutputFormat, quality: Int, file: File, meta: PhotoMeta) {
        when (format) {
            com.ultracamera.pro.settings.OutputFormat.PNG -> {
                val bmp = yuvToBitmap(frame)
                FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bmp.recycle()
                writeExif(file, meta, frame.width, frame.height)
            }
            com.ultracamera.pro.settings.OutputFormat.HEIF -> {
                if (!encodeHeif(frame, quality, file, meta)) {
                    // No HEVC encoder for this size: fall back to max-quality JPEG (caller renames).
                    file.writeBytes(yuvToJpeg(frame, 100))
                    writeExif(file, meta, frame.width, frame.height)
                }
            }
            else -> {
                file.writeBytes(yuvToJpeg(frame, quality))
                writeExif(file, meta, frame.width, frame.height)
            }
        }
    }

    /** @return false if HEIF encoding is unavailable. */
    fun encodeHeif(frame: YuvFrame, quality: Int, file: File, meta: PhotoMeta): Boolean {
        var bmp: Bitmap? = null
        return try {
            bmp = yuvToBitmap(frame)
            val writer = HeifWriter.Builder(file.absolutePath, frame.width, frame.height, HeifWriter.INPUT_MODE_BITMAP)
                .setQuality(quality.coerceIn(0, 100))
                .setGridEnabled(true)
                .build()
            writer.start()
            writer.addBitmap(bmp)
            exifBlock(meta, frame.width, frame.height)?.let {
                try { writer.addExifData(0, it, 0, it.size) } catch (e: Exception) { Log.w(TAG, "HEIF EXIF: ${e.message}") }
            }
            writer.stop(30_000)
            writer.close()
            true
        } catch (e: Exception) {
            Log.w(TAG, "HEIF encode failed: ${e.message}")
            file.delete()
            false
        } finally {
            bmp?.recycle()
        }
    }

    /**
     * Builds a raw EXIF block ("Exif\0\0" + TIFF) by writing the attributes into a tiny JPEG with
     * ExifInterface and extracting its APP1 segment (used for HEIF, which ExifInterface can't write).
     */
    private fun exifBlock(meta: PhotoMeta, w: Int, h: Int): ByteArray? = try {
        val tmp = File.createTempFile("exif", ".jpg")
        val small = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        FileOutputStream(tmp).use { small.compress(Bitmap.CompressFormat.JPEG, 50, it) }
        small.recycle()
        writeExif(tmp, meta, w, h)
        val b = tmp.readBytes()
        tmp.delete()
        var i = 2
        var block: ByteArray? = null
        while (i + 4 < b.size && b[i] == 0xFF.toByte()) {
            val marker = b[i + 1].toInt() and 0xFF
            val len = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
            if (marker == 0xE1) { block = b.copyOfRange(i + 4, i + 2 + len); break }
            i += 2 + len
        }
        block
    } catch (e: Exception) { null }

    fun writeExif(file: File, meta: PhotoMeta, width: Int, height: Int) {
        try {
            val exif = ExifInterface(file.absolutePath)
            applyMeta(exif, meta, width, height)
            exif.saveAttributes()
        } catch (e: Exception) {
            Log.w(TAG, "EXIF write failed: ${e.message}")
        }
    }

    fun applyMeta(exif: ExifInterface, meta: PhotoMeta, width: Int, height: Int) {
        val dt = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(meta.date)
        exif.setAttribute(ExifInterface.TAG_MAKE, meta.make)
        exif.setAttribute(ExifInterface.TAG_MODEL, meta.model)
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, meta.software)
        exif.setAttribute(ExifInterface.TAG_DATETIME, dt)
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dt)
        exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dt)
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, meta.orientation.toString())
        exif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, width.toString())
        exif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, height.toString())
        exif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
        exif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
        meta.exposureNs?.let { exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
        meta.iso?.let {
            exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString())
        }
        meta.fNumber?.let { exif.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
        meta.focalMm?.let { exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 1000).roundToInt()}/1000") }
        meta.focal35?.let { exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, it.toString()) }
        exif.setAttribute(ExifInterface.TAG_FLASH, if (meta.flashFired) "1" else "0")
        exif.setAttribute(ExifInterface.TAG_WHITE_BALANCE, if (meta.manualWb) "1" else "0")
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_MODE, if (meta.manualExposure) "1" else "0")
        exif.setAttribute(ExifInterface.TAG_COLOR_SPACE, "1")
        meta.lensModel?.let { exif.setAttribute(ExifInterface.TAG_LENS_MODEL, it) }
        if (meta.description.isNotEmpty()) {
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, meta.description.take(1800))
            exif.setAttribute(ExifInterface.TAG_USER_COMMENT, meta.description.take(1800))
        }
    }

    /**
     * Decodes a region of a JPEG into a [YuvFrame] in horizontal strips (bounded memory even for
     * 50-200 MP sources).
     */
    fun decodeJpegRegionToYuv(jpeg: ByteArray, region: Rect): YuvFrame {
        val r = Rect(region.left and 1.inv(), region.top and 1.inv(), region.left + (region.width() and 1.inv()), region.top + (region.height() and 1.inv()))
        val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size)
        else @Suppress("DEPRECATION") BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)
        val w = r.width()
        val h = r.height()
        val out = YuvFrame(w, h)
        val strip = 256
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val px = IntArray(w * strip)
        var y = 0
        while (y < h) {
            val sh = minOf(strip, h - y)
            val bmp = decoder.decodeRegion(Rect(r.left, r.top + y, r.right, r.top + y + sh), opts)
            bmp.getPixels(px, 0, w, 0, 0, w, sh)
            bmp.recycle()
            for (yy in 0 until sh) {
                val row = (y + yy) * w
                for (x in 0 until w) {
                    val p = px[yy * w + x]
                    val rr = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    out.y[row + x] = clampByte((306 * rr + 601 * g + 117 * b) shr 10)
                }
            }
            for (cy in 0 until sh / 2) {
                val crow = ((y / 2) + cy) * (w / 2)
                for (cx in 0 until w / 2) {
                    var su = 0
                    var sv = 0
                    for (j in 0..1) for (i in 0..1) {
                        val p = px[(2 * cy + j) * w + 2 * cx + i]
                        val rr = (p shr 16) and 0xFF
                        val g = (p shr 8) and 0xFF
                        val b = p and 0xFF
                        su += ((-173 * rr - 339 * g + 512 * b) shr 10) + 128
                        sv += ((512 * rr - 429 * g - 83 * b) shr 10) + 128
                    }
                    out.u[crow + cx] = clampByte(su / 4)
                    out.v[crow + cx] = clampByte(sv / 4)
                }
            }
            y += sh
        }
        decoder.recycle()
        return out
    }

    fun jpegSize(jpeg: ByteArray): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        return o.outWidth to o.outHeight
    }
}
