package com.ultracamera.imaging

import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Scene categories (decided by the app's on-device classifier and/or user choice). */
enum class SceneType { GENERAL, LANDSCAPE, ARCHITECTURE, PORTRAIT, NIGHT, FOOD, MACRO, TEXT }

/**
 * Region-aware enhancement ("AI enhance"). Pixels are softly classified into sky, vegetation and
 * skin using colour, brightness, texture and position cues; each region gets restrained,
 * content-preserving treatment (noise reduction strength, local contrast, sharpening level).
 *
 * Rules: no synthesis of new texture, no object replacement, no geometry changes. All operations
 * are standard tone/denoise/sharpen operators modulated by masks.
 */
class SceneEnhancer {

    class Masks(val width: Int, val height: Int, val sky: ByteArray, val vegetation: ByteArray, val skin: ByteArray) {
        fun coverage(m: ByteArray): Float {
            var s = 0L
            for (b in m) s += b.u8()
            return s / (255f * m.size)
        }
    }

    /** Computes soft masks at chroma resolution. */
    fun computeMasks(img: YuvFrame): Masks {
        val cw = img.cw
        val ch = img.ch
        val w = img.width
        val sky = FloatPlane(cw, ch)
        val veg = FloatPlane(cw, ch)
        val skin = FloatPlane(cw, ch)
        // Texture measure at chroma resolution (local gradient of luma).
        Parallel.forRows(ch) { y ->
            for (x in 0 until cw) {
                val i = y * cw + x
                val li = 2 * y * w + 2 * x
                val l = (img.y[li].u8() + img.y[li + 1].u8() + img.y[li + w].u8() + img.y[li + w + 1].u8()) / 4f
                val u = img.u[i].u8() - 128f
                val v = img.v[i].u8() - 128f
                val mag = sqrt(u * u + v * v)
                val hue = Math.toDegrees(atan2(v.toDouble(), u.toDouble())).toFloat()
                val tex = if (x in 1 until cw - 1 && y in 1 until ch - 1) {
                    val lx = img.y[li + 2].u8() - img.y[li - 2].u8()
                    val ly = img.y[li + 2 * w].u8() - img.y[li - 2 * w].u8()
                    (kotlin.math.abs(lx) + kotlin.math.abs(ly)) / 2f
                } else 0f
                val smooth = max(0f, 1f - tex / 10f)
                val upper = max(0f, 1f - y.toFloat() / (ch * 0.75f))
                // Sky: blue hue and bright, or very bright and neutral; smooth; upper frame prior.
                val blue = if (hue in -70f..-5f && mag > 6f && l > 80f) min(1f, (mag - 6f) / 12f) else 0f
                val overcast = if (l > 190f && mag < 10f) 0.6f else 0f
                sky.data[i] = max(blue, overcast) * smooth * (0.35f + 0.65f * upper)
                // Vegetation: green/yellow-green hue, moderate luma.
                veg.data[i] = if (hue in -175f..-100f && mag > 5f && l in 15f..225f) min(1f, (mag - 5f) / 10f) else 0f
                // Skin: elliptical cluster in CbCr around (102,153).
                val du = (u + 128f - 102f) / 22f
                val dv = (v + 128f - 153f) / 18f
                val d2 = du * du + dv * dv
                skin.data[i] = if (l in 35f..245f && d2 < 1f) (1f - d2) else 0f
            }
        }
        fun toBytes(p: FloatPlane): ByteArray {
            val b = Filters.boxBlur(Filters.boxBlur(p, 3), 3)
            return ByteArray(cw * ch) { clampByte(b.data[it] * 255f) }
        }
        return Masks(cw, ch, toBytes(sky), toBytes(veg), toBytes(skin))
    }

    /** Upsamples a chroma-resolution mask to luma resolution (nearest; masks are already smooth). */
    private fun lumaMask(m: ByteArray, img: YuvFrame, transform: (Int) -> Int): ByteArray {
        val w = img.width
        val cw = img.cw
        val out = ByteArray(w * img.height)
        Parallel.forRows(img.height) { y ->
            val row = (y / 2) * cw
            for (x in 0 until w) out[y * w + x] = transform(m[row + x / 2].u8()).toByte()
        }
        return out
    }

    /**
     * Applies scene-adaptive enhancement and final sharpening.
     * @param strength 0..1 (0 = only the profile's base sharpening).
     */
    fun enhance(img: YuvFrame, scene: SceneType, strength: Float, noiseSigma: Float, baseSharpen: Float) {
        val s = strength.coerceIn(0f, 1f)
        val masks = computeMasks(img)
        if (s > 0f) {
            // Sky: smooth gradients (noise), keep clouds (bilateral preserves edges).
            if (masks.coverage(masks.sky) > 0.01f) {
                val skyMask = lumaMask(masks.sky, img) { it }
                Denoise.luma(img, noiseSigma, 0.6f * s, skyMask)
            }
            // Chroma noise is never "detail": remove more of it in every scene.
            Denoise.chroma(img, noiseSigma, (0.35f + 0.4f * s).coerceAtMost(1f), if (scene == SceneType.NIGHT) 4 else 3)
            // Vegetation and landscapes: local contrast to reveal existing texture.
            val clarity = when (scene) {
                SceneType.LANDSCAPE -> 0.14f
                SceneType.ARCHITECTURE -> 0.16f
                SceneType.FOOD -> 0.08f
                SceneType.TEXT -> 0.12f
                SceneType.PORTRAIT -> 0f
                SceneType.NIGHT -> 0.04f
                else -> 0.07f
            } * s
            if (clarity > 0f) {
                // Exclude sky (avoid halos around horizon) and skin.
                val m = ByteArray(masks.sky.size) {
                    (255 - max(masks.sky[it].u8(), masks.skin[it].u8())).toByte()
                }
                Sharpen.localContrast(img, 40f, clarity, lumaMask(m, img) { it })
            }
            if (masks.coverage(masks.vegetation) > 0.01f && scene != SceneType.PORTRAIT) {
                Sharpen.localContrast(img, 12f, 0.10f * s, lumaMask(masks.vegetation, img) { it })
            }
            // Gentle colour care: slightly richer sky/foliage, untouched skin.
            adjustRegionSaturation(img, masks, s)
        }
        // Final sharpening, reduced on skin and smooth sky.
        val sharp = baseSharpen * when (scene) {
            SceneType.PORTRAIT -> 0.5f
            SceneType.NIGHT -> 0.6f
            SceneType.TEXT, SceneType.ARCHITECTURE -> 1.25f
            else -> 1f
        }
        if (sharp > 0f) {
            val protect = ByteArray(masks.sky.size) {
                (255 - max(masks.skin[it].u8() * 6 / 10, masks.sky[it].u8() * 7 / 10)).toByte()
            }
            Sharpen.unsharpLuma(img, 1.0f, sharp, threshold = max(1.5f, noiseSigma * 1.5f), mask = lumaMask(protect, img) { it })
        }
    }

    private fun adjustRegionSaturation(img: YuvFrame, m: Masks, s: Float) {
        val n = img.cw * img.ch
        Parallel.forChunks(n, 65536) { a, b ->
            for (i in a until b) {
                val gain = 1f + s * (0.06f * m.sky[i].u8() / 255f + 0.06f * m.vegetation[i].u8() / 255f) *
                    (1f - m.skin[i].u8() / 255f)
                if (gain == 1f) continue
                img.u[i] = clampByte((img.u[i].u8() - 128) * gain + 128f)
                img.v[i] = clampByte((img.v[i].u8() - 128) * gain + 128f)
            }
        }
    }
}
