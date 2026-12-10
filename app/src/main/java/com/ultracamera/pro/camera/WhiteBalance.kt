package com.ultracamera.pro.camera

import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * Converts a correlated colour temperature (Kelvin) into white-balance channel gains using the
 * sensor's own calibration (DNG-style colour matrices for two reference illuminants, interpolated
 * in inverse temperature). Falls back to a blackbody approximation anchored to the current auto
 * white balance when the camera does not publish calibration data.
 */
class WhiteBalance(private val caps: CameraCaps) {

    private val cm1 = caps.colorTransform1?.toMatrix()
    private val cm2 = caps.colorTransform2?.toMatrix()
    private val cc1 = caps.calibrationTransform1?.toMatrix() ?: identity()
    private val cc2 = caps.calibrationTransform2?.toMatrix() ?: identity()
    private val t1 = illuminantCct(caps.referenceIlluminant1 ?: 0)
    private val t2 = illuminantCct(caps.referenceIlluminant2?.toInt() ?: 0)

    val isCalibrated: Boolean get() = cm1 != null && cm2 != null && t1 > 0 && t2 > 0 && t1 != t2

    /** Gains that neutralize an illuminant of [kelvin], with a green/magenta [tint] (-50..50). */
    fun gainsFor(kelvin: Int, tint: Int, autoGains: RggbChannelVector?): RggbChannelVector {
        val neutral = if (isCalibrated) neutralCalibrated(kelvin.toDouble()) else null
        val g = if (neutral != null) {
            doubleArrayOf(neutral[1] / neutral[0], 1.0, neutral[1] / neutral[2])
        } else {
            // Fallback: blackbody RGB, anchored to current auto gains assumed near 5500 K.
            val bb = blackbodyRgb(kelvin.toDouble())
            val ref = blackbodyRgb(5500.0)
            val ar = autoGains?.red?.toDouble() ?: 2.0
            val ab = autoGains?.blue?.toDouble() ?: 1.6
            doubleArrayOf(ar * (ref[0] / ref[1]) / (bb[0] / bb[1]), 1.0, ab * (ref[2] / ref[1]) / (bb[2] / bb[1]))
        }
        // Tint: scale green relative to red/blue.
        val tintF = 1.0 + tint / 250.0
        val gG = tintF
        val norm = max(1e-3, minOf(g[0], gG, g[2]))
        return RggbChannelVector(
            (g[0] / norm).toFloat(), (gG / norm).toFloat(), (gG / norm).toFloat(), (g[2] / norm).toFloat(),
        )
    }

    /** Estimates the colour temperature represented by the current AWB gains (for UI display). */
    fun estimateKelvin(gains: RggbChannelVector): Int {
        val target = ln(gains.red.toDouble() / gains.blue.toDouble())
        var lo = 2000.0
        var hi = 12000.0
        if (!isCalibrated) return 0
        fun f(t: Double): Double {
            val n = neutralCalibrated(t) ?: return 0.0
            return ln((n[1] / n[0]) / (n[1] / n[2]))
        }
        // ln(gainR/gainB) increases monotonically with temperature.
        repeat(30) {
            val mid = (lo + hi) / 2
            if (f(mid) > target) hi = mid else lo = mid
        }
        return ((lo + hi) / 2 / 50).toInt() * 50
    }

    private fun neutralCalibrated(t: Double): DoubleArray? {
        val a = cm1 ?: return null
        val b = cm2 ?: return null
        val inv = 1.0 / t
        val inv1 = 1.0 / t1
        val inv2 = 1.0 / t2
        var g = (inv - inv2) / (inv1 - inv2)
        g = g.coerceIn(0.0, 1.0)
        val cm = DoubleArray(9) { g * a[it] + (1 - g) * b[it] }
        val cc = DoubleArray(9) { g * cc1[it] + (1 - g) * cc2[it] }
        val xyz = whitepointXyz(t)
        val cam = mul(cm, xyz)
        val n = mul(cc, cam)
        if (n.any { it <= 0 }) return null
        return n
    }

    companion object {
        fun ColorSpaceTransform.toMatrix(): DoubleArray {
            val tmp = Array(9) { android.util.Rational(0, 1) }
            copyElements(tmp, 0)
            return DoubleArray(9) { tmp[it].toDouble() }
        }

        fun identity() = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

        fun mul(m: DoubleArray, v: DoubleArray) = doubleArrayOf(
            m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
            m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
            m[6] * v[0] + m[7] * v[1] + m[8] * v[2],
        )

        /** CCT of EXIF/DNG LightSource codes used by Camera2 SENSOR_REFERENCE_ILLUMINANT. */
        fun illuminantCct(code: Int): Double = when (code) {
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT -> 5500.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLUORESCENT -> 4150.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN -> 2856.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLASH -> 5500.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER -> 5500.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER -> 6500.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_SHADE -> 7500.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT_FLUORESCENT -> 6430.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAY_WHITE_FLUORESCENT -> 5000.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_COOL_WHITE_FLUORESCENT -> 4150.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_WHITE_FLUORESCENT -> 3450.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A -> 2856.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_B -> 4874.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_C -> 6774.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55 -> 5503.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65 -> 6504.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75 -> 7504.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50 -> 5003.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_ISO_STUDIO_TUNGSTEN -> 3200.0
            else -> 0.0
        }

        /** CIE XYZ (Y=1) of the white point of a CCT: daylight locus >= 4000 K, Planckian below. */
        fun whitepointXyz(t: Double): DoubleArray {
            val (x, y) = if (t >= 4000) {
                val xd = if (t <= 7000) -4.6070e9 / t.pow(3) + 2.9678e6 / t.pow(2) + 0.09911e3 / t + 0.244063
                else -2.0064e9 / t.pow(3) + 1.9018e6 / t.pow(2) + 0.24748e3 / t + 0.237040
                xd to (-3.0 * xd * xd + 2.87 * xd - 0.275)
            } else {
                // Kim et al. cubic spline approximation of the Planckian locus.
                val xc = if (t <= 4000) -0.2661239e9 / t.pow(3) - 0.2343589e6 / t.pow(2) + 0.8776956e3 / t + 0.179910
                else -3.0258469e9 / t.pow(3) + 2.1070379e6 / t.pow(2) + 0.2226347e3 / t + 0.240390
                val yc = if (t <= 2222) -1.1063814 * xc.pow(3) - 1.34811020 * xc * xc + 2.18555832 * xc - 0.20219683
                else -0.9549476 * xc.pow(3) - 1.37418593 * xc * xc + 2.09137015 * xc - 0.16748867
                xc to yc
            }
            return doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
        }

        /** Approximate sRGB of a blackbody (Tanner Helland fit), linear-ish 0..1. */
        fun blackbodyRgb(kelvin: Double): DoubleArray {
            val t = kelvin / 100.0
            val r = if (t <= 66) 255.0 else 329.698727446 * (t - 60).pow(-0.1332047592)
            val g = if (t <= 66) 99.4708025861 * ln(t) - 161.1195681661 else 288.1221695283 * (t - 60).pow(-0.0755148492)
            val b = if (t >= 66) 255.0 else if (t <= 19) 0.0 else 138.5177312231 * ln(t - 10) - 305.0447927307
            fun lin(c: Double) = (c.coerceIn(1.0, 255.0) / 255.0).pow(2.2)
            return doubleArrayOf(lin(r), lin(g), lin(b))
        }

        @Suppress("unused")
        private fun smooth(x: Double) = 1 / (1 + exp(-x))
    }
}
