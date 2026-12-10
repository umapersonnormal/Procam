package com.ultracamera.pro.camera

import android.graphics.PointF

enum class FlashMode { OFF, AUTO, ON, TORCH }
enum class Metering { MATRIX, CENTER, SPOT }
enum class FocusMode { CONTINUOUS, SINGLE, MACRO, MANUAL }

/** AWB presets (map to CONTROL_AWB_MODE_*) plus manual Kelvin. */
enum class WbMode { AUTO, DAYLIGHT, CLOUDY, SHADE, INCANDESCENT, FLUORESCENT, KELVIN }

/**
 * User-facing capture parameters. Immutable; the controller rebuilds its repeating request on every
 * change. Manual values are always clamped to the hardware ranges before use.
 */
data class CaptureSettings(
    val isoAuto: Boolean = true,
    val iso: Int = 100,
    val shutterAuto: Boolean = true,
    val exposureNs: Long = 16_666_666L,
    /** Exposure compensation in EV (applied via AE compensation or our own semi-auto loop). */
    val ev: Float = 0f,
    val focusMode: FocusMode = FocusMode.CONTINUOUS,
    /** Manual focus distance in diopters (0 = infinity). */
    val focusDiopters: Float = 0f,
    val wbMode: WbMode = WbMode.AUTO,
    val kelvin: Int = 5500,
    /** Tint (green-magenta) in -50..50. */
    val tint: Int = 0,
    val flash: FlashMode = FlashMode.OFF,
    val zoomRatio: Float = 1f,
    val metering: Metering = Metering.MATRIX,
    /** Normalized point in sensor coordinates for touch AF/AE (null = whole frame). */
    val touchPoint: PointF? = null,
    val aeLock: Boolean = false,
    val awbLock: Boolean = false,
    val afLocked: Boolean = false,
    val ois: Boolean = true,
    /** Request ISP noise reduction / edge processing at high quality (false = minimal processing). */
    val highQualityIsp: Boolean = true,
    /** Pro RAW users often prefer neutral ISP processing for the JPEG companion. */
    val minimalIspSharpening: Boolean = false,
    val faceDetection: Boolean = false,
) {
    val isFullAuto get() = isoAuto && shutterAuto
    val isFullManual get() = !isoAuto && !shutterAuto
}

/** Real-time values reported by the camera for the latest preview frame. */
data class LiveInfo(
    val iso: Int = 0,
    val exposureNs: Long = 0,
    val focusDiopters: Float = 0f,
    val aperture: Float = 0f,
    val focalLength: Float = 0f,
    val afState: Int = 0,
    val aeState: Int = 0,
    val awbState: Int = 0,
    val estimatedKelvin: Int = 0,
    val zoomRatio: Float = 1f,
    val frameDurationNs: Long = 0,
    val faces: Int = 0,
    val activePhysicalId: String? = null,
)
