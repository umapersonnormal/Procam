package com.ultracamera.pro.capture

import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.ultracamera.imaging.FloatPlane
import com.ultracamera.imaging.Resample
import com.ultracamera.imaging.CropRect
import com.ultracamera.imaging.SceneType
import com.ultracamera.imaging.YuvFrame
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * On-device ML (Google ML Kit, bundled models, no network): person segmentation for portrait
 * background blur, and image labelling to choose scene-specific processing. Results only steer
 * standard image operators; no content is generated.
 */
object MlHelpers {
    private const val TAG = "MlHelpers"

    private val segmenter by lazy {
        Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .build(),
        )
    }
    private val labeler by lazy { ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.55f).build()) }

    private fun smallBitmap(frame: YuvFrame, maxSide: Int): Bitmap {
        val scale = maxSide.toFloat() / maxOf(frame.width, frame.height)
        val w = ((frame.width * scale).toInt() and 1.inv()).coerceAtLeast(2)
        val h = ((frame.height * scale).toInt() and 1.inv()).coerceAtLeast(2)
        val small = Resample.resample(frame, CropRect(0, 0, frame.width, frame.height), w, h)
        return Encoding.yuvToBitmap(small)
    }

    /** Subject (person) probability mask, or null if no person / model unavailable. */
    fun personMask(frame: YuvFrame): FloatPlane? = try {
        val bmp = smallBitmap(frame, 512)
        val mask = Tasks.await(segmenter.process(InputImage.fromBitmap(bmp, 0)), 10, TimeUnit.SECONDS)
        val w = mask.width
        val h = mask.height
        val buf = mask.buffer.order(ByteOrder.nativeOrder())
        buf.rewind()
        val plane = FloatPlane(w, h)
        var sum = 0f
        for (i in 0 until w * h) { val v = buf.float; plane.data[i] = v; sum += v }
        bmp.recycle()
        if (sum / (w * h) < 0.02f) null else plane
    } catch (e: Exception) {
        Log.w(TAG, "Segmentation unavailable: ${e.message}")
        null
    }

    /** Scene category from image labels (falls back to GENERAL). */
    fun classifyScene(frame: YuvFrame, lowLight: Boolean): Pair<SceneType, List<String>> {
        if (lowLight) return SceneType.NIGHT to listOf("low-light (exposure metadata)")
        return try {
            val bmp = smallBitmap(frame, 384)
            val labels = Tasks.await(labeler.process(InputImage.fromBitmap(bmp, 0)), 10, TimeUnit.SECONDS)
            bmp.recycle()
            val names = labels.sortedByDescending { it.confidence }.map { it.text }
            val set = names.map { it.lowercase() }.toSet()
            fun any(vararg k: String) = k.any { it in set }
            val scene = when {
                any("selfie", "smile", "beard", "skin", "eyelash", "hair") -> SceneType.PORTRAIT
                any("food", "dessert", "cake", "pizza", "fruit", "vegetable", "cuisine", "bread", "cookie") -> SceneType.FOOD
                any("skyscraper", "building", "tower", "bridge", "church", "castle", "monument", "stairs", "architecture") -> SceneType.ARCHITECTURE
                any("sky", "mountain", "lake", "beach", "sea", "river", "field", "forest", "tree", "sunset", "cloud", "waterfall", "grass", "garden", "plant") -> SceneType.LANDSCAPE
                any("paper", "poster", "menu", "receipt", "newspaper") -> SceneType.TEXT
                any("flower", "insect", "butterfly", "bee") -> SceneType.MACRO
                else -> SceneType.GENERAL
            }
            scene to names.take(5)
        } catch (e: Exception) {
            Log.w(TAG, "Labeling unavailable: ${e.message}")
            SceneType.GENERAL to emptyList()
        }
    }
}
