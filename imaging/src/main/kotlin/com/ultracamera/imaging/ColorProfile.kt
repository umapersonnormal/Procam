package com.ultracamera.imaging

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Image profiles ("looks"), implemented as restrained YUV-domain operations:
 * luma tone curve, saturation/vibrance with skin-tone protection, and optional split toning.
 * None of them add or remove image content.
 */
enum class ColorProfile(
    val id: String,
    val contrast: Float,
    val blackLift: Float,
    val highlightRolloff: Float,
    val saturation: Float,
    val vibrance: Float,
    val shadowTintU: Float = 0f,
    val shadowTintV: Float = 0f,
    val highlightTintU: Float = 0f,
    val highlightTintV: Float = 0f,
    /** Default sharpening amount for this profile (0..1). */
    val sharpen: Float,
) {
    /** ISP-faithful: identity tone, no colour change. */
    NATURAL("natural", 0f, 0f, 0f, 1f, 0f, sharpen = 0.15f),
    VIVID("vivid", 0.22f, 0f, 0.2f, 1.12f, 0.18f, sharpen = 0.25f),
    /** Accurate colour, slightly more highlight headroom, minimal sharpening. */
    PROFESSIONAL("professional", 0.05f, 0f, 0.35f, 1f, 0.04f, sharpen = 0.1f),
    /** Soft highlight roll-off, gentle lifted blacks, teal shadows / warm highlights. */
    CINEMATIC("cinematic", 0.1f, 0.025f, 0.6f, 0.92f, 0f, 3.5f, -3.5f, -3f, 3.5f, sharpen = 0.05f),
    /** Flat, low-contrast output that preserves maximum latitude for later grading. */
    NEUTRAL("neutral", -0.25f, 0.02f, 0.5f, 0.9f, 0f, sharpen = 0f);

    val isIdentity: Boolean get() = this == NATURAL

    fun apply(img: YuvFrame) {
        if (contrast != 0f || blackLift != 0f || highlightRolloff != 0f) {
            ToneMapping.applyLut(img, ToneMapping.sCurve(contrast, blackLift, highlightRolloff))
        }
        val needsChroma = saturation != 1f || vibrance != 0f || shadowTintU != 0f || shadowTintV != 0f ||
            highlightTintU != 0f || highlightTintV != 0f
        if (!needsChroma) return
        val cw = img.cw
        val ch = img.ch
        val w = img.width
        Parallel.forRows(ch) { y ->
            for (x in 0 until cw) {
                val ci = y * cw + x
                val li = 2 * y * w + 2 * x
                val luma = (img.y[li].u8() + img.y[li + 1].u8() + img.y[li + w].u8() + img.y[li + w + 1].u8()) * 0.25f
                var cu = img.u[ci].u8() - 128f
                var cv = img.v[ci].u8() - 128f
                val mag = sqrt(cu * cu + cv * cv)
                var s = saturation * (1f + vibrance * max(0f, 1f - mag / 60f))
                // Skin-tone protection (YCbCr skin cluster): limit boost to keep skin natural.
                val cb = cu + 128f
                val cr = cv + 128f
                if (cb in 77f..127f && cr in 133f..173f && s > 1f) s = 1f + (s - 1f) * 0.3f
                cu *= s
                cv *= s
                val t = luma / 255f
                val ws = (1f - t) * (1f - t)
                val wh = t * t
                cu += shadowTintU * ws + highlightTintU * wh
                cv += shadowTintV * ws + highlightTintV * wh
                img.u[ci] = clampByte(cu + 128f)
                img.v[ci] = clampByte(cv + 128f)
            }
        }
    }

    companion object {
        fun fromId(id: String?): ColorProfile = entries.firstOrNull { it.id == id } ?: NATURAL
    }
}

/** YUV <-> RGB (full-range BT.601, the JFIF convention used by Android camera YUV). */
object ColorConvert {
    fun yuvToArgb(y: Int, u: Int, v: Int): Int {
        val cu = u - 128
        val cv = v - 128
        val r = y + ((1436 * cv) shr 10)
        val g = y - ((352 * cu + 731 * cv) shr 10)
        val b = y + ((1815 * cu) shr 10)
        return (0xFF shl 24) or (clamp(r) shl 16) or (clamp(g) shl 8) or clamp(b)
    }

    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

    /** Converts rows [y0, y1) of a frame to ARGB pixels (row-major, width = frame width). */
    fun rowsToArgb(f: YuvFrame, y0: Int, y1: Int, out: IntArray) {
        val w = f.width
        for (y in y0 until y1) {
            val crow = (y / 2) * f.cw
            val orow = (y - y0) * w
            for (x in 0 until w) {
                val ci = crow + x / 2
                out[orow + x] = yuvToArgb(f.y[y * w + x].u8(), f.u[ci].u8(), f.v[ci].u8())
            }
        }
    }

    /** ARGB pixels -> YuvFrame (2x2 chroma averaging). */
    fun argbToYuv(argb: IntArray, w: Int, h: Int): YuvFrame {
        val f = YuvFrame(w, h)
        Parallel.forRows(h / 2) { cy ->
            for (cx in 0 until w / 2) {
                var su = 0
                var sv = 0
                for (j in 0..1) for (i in 0..1) {
                    val x = cx * 2 + i
                    val y = cy * 2 + j
                    val p = argb[y * w + x]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val yy = (306 * r + 601 * g + 117 * b) shr 10
                    f.y[y * w + x] = min(255, yy).toByte()
                    su += ((-173 * r - 339 * g + 512 * b) shr 10) + 128
                    sv += ((512 * r - 429 * g - 83 * b) shr 10) + 128
                }
                f.u[cy * (w / 2) + cx] = clampByte(su / 4)
                f.v[cy * (w / 2) + cx] = clampByte(sv / 4)
            }
        }
        return f
    }
}
