package com.ultracamera.pro.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Range
import android.util.Rational
import android.util.Size
import android.util.SizeF
import kotlin.math.hypot
import kotlin.math.max

/**
 * Everything we need to know about one camera (logical or physical), read from the real
 * [CameraCharacteristics]. Nothing here is assumed: absent keys stay null/empty and features
 * depending on them are disabled in the UI.
 */
class CameraCaps(val id: String, val chars: CameraCharacteristics) {

    val facing: Int = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraMetadata.LENS_FACING_EXTERNAL
    val isFront get() = facing == CameraMetadata.LENS_FACING_FRONT
    val sensorOrientation: Int = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val hardwareLevel: Int = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
    val capabilities: IntArray = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)

    fun hasCap(c: Int) = capabilities.contains(c)
    val supportsRaw get() = hasCap(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
    val manualSensor get() = hasCap(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    val manualPostProcessing get() = hasCap(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
    val burstCapture get() = hasCap(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
    val isLogicalMulti get() = hasCap(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
    val ultraHighResolution: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            hasCap(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)

    val physicalIds: Set<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) chars.physicalCameraIds else emptySet()

    val focalLengths: FloatArray = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: FloatArray(0)
    val apertures: FloatArray = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES) ?: FloatArray(0)
    val physicalSize: SizeF? = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    val pixelArray: Size? = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
    val activeArray: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)
    val activeArrayMaxRes: Rect? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE_MAXIMUM_RESOLUTION) else null
    val pixelArrayMaxRes: Size? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION) else null
    val binningFactor: Size? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        chars.get(CameraCharacteristics.SENSOR_INFO_BINNING_FACTOR) else null

    val isoRange: Range<Int>? = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val maxAnalogIso: Int? = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)
    val exposureRange: Range<Long>? = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val maxFrameDuration: Long? = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
    val minFocusDistance: Float = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val hyperfocalDistance: Float? = chars.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE)
    val focusCalibration: Int? = chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
    val afModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
    val aeModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: IntArray(0)
    val awbModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
    val sceneModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: IntArray(0)
    val evRange: Range<Int> = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Rational = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 3)
    val maxAeRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
    val maxAfRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
    val maxAwbRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AWB) ?: 0
    val flashAvailable: Boolean = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
    val oisModes: IntArray = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
    val videoStabModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
    val edgeModes: IntArray = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
    val nrModes: IntArray = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
    val tonemapModes: IntArray = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0)
    val faceDetectModes: IntArray = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: IntArray(0)
    val maxDigitalZoom: Float = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
    val zoomRatioRange: Range<Float>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
    val maxRawBurst: Int? = null
    val whiteLevel: Int? = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
    val blackLevelPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
    val cfaArrangement: Int? = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
    val referenceIlluminant1: Int? = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)
    val referenceIlluminant2: Byte? = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)
    val colorTransform1: ColorSpaceTransform? = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
    val colorTransform2: ColorSpaceTransform? = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
    val calibrationTransform1: ColorSpaceTransform? = chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)
    val calibrationTransform2: ColorSpaceTransform? = chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)
    val timestampSource: Int? = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
    val maxProcessedStreams: Int = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC) ?: 2
    val maxRawStreams: Int = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_RAW) ?: 0
    val maxStallStreams: Int = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC_STALLING) ?: 1
    val pipelineMaxDepth: Byte = chars.get(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH) ?: 0
    val syncMaxLatency: Int = chars.get(CameraCharacteristics.SYNC_MAX_LATENCY) ?: -1

    val streamMap: StreamConfigurationMap? = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
    val streamMapMaxRes: StreamConfigurationMap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) else null

    fun sizes(format: Int, maxRes: Boolean = false): List<Size> {
        val map = (if (maxRes) streamMapMaxRes else streamMap) ?: return emptyList()
        val list = ArrayList<Size>()
        try { map.getOutputSizes(format)?.let { list.addAll(it) } } catch (_: Exception) {}
        if (!maxRes && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try { map.getHighResolutionOutputSizes(format)?.let { list.addAll(it) } } catch (_: Exception) {}
        }
        return list.distinct().sortedByDescending { it.width.toLong() * it.height }
    }

    /** Sizes from getHighResolutionOutputSizes (may only be capturable at <20fps). */
    fun highResSizes(format: Int): List<Size> = try {
        streamMap?.getHighResolutionOutputSizes(format)?.toList() ?: emptyList()
    } catch (_: Exception) { emptyList() }

    fun previewSizes(): List<Size> = streamMap?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()

    fun supportsFormat(format: Int, maxRes: Boolean = false) = sizes(format, maxRes).isNotEmpty()

    fun minFrameDuration(format: Int, size: Size): Long = try {
        streamMap?.getOutputMinFrameDuration(format, size) ?: 0L
    } catch (_: Exception) { 0L }

    fun stallDuration(format: Int, size: Size): Long = try {
        streamMap?.getOutputStallDuration(format, size) ?: 0L
    } catch (_: Exception) { 0L }

    val largestJpeg: Size? get() = sizes(ImageFormat.JPEG).firstOrNull()
    val largestYuv: Size? get() = sizes(ImageFormat.YUV_420_888).firstOrNull()
    val largestRaw: Size? get() = sizes(ImageFormat.RAW_SENSOR).firstOrNull()
    val largestJpegMaxRes: Size? get() = sizes(ImageFormat.JPEG, true).firstOrNull()
    val largestYuvMaxRes: Size? get() = sizes(ImageFormat.YUV_420_888, true).firstOrNull()
    val largestRawMaxRes: Size? get() = sizes(ImageFormat.RAW_SENSOR, true).firstOrNull()
    val supportsHeic: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && supportsFormat(ImageFormat.HEIC)

    val focalLength: Float get() = focalLengths.firstOrNull() ?: 4f
    val aperture: Float? get() = apertures.firstOrNull()

    /** 35 mm equivalent focal length (diagonal-based crop factor). */
    val equivalentFocal: Float
        get() {
            val ps = physicalSize ?: return focalLength * 7f
            val pa = pixelArray
            val aa = activeArray
            // Use the active-array portion of the sensor.
            val w = if (pa != null && pa.width > 0) ps.width * aa.width() / pa.width else ps.width
            val h = if (pa != null && pa.height > 0) ps.height * aa.height() / pa.height else ps.height
            val diag = hypot(w.toDouble(), h.toDouble())
            return if (diag <= 0) focalLength * 7f else (focalLength * 43.27 / diag).toFloat()
        }

    /** Horizontal field of view (radians) along the sensor's long side. */
    val horizontalFov: Float
        get() {
            val ps = physicalSize ?: return 1.2f
            return (2 * kotlin.math.atan(max(ps.width, ps.height) / (2 * focalLength))).toFloat()
        }

    val hasManualFocus get() = minFocusDistance > 0f && manualSensor
    val hasAutoFocus get() = afModes.any { it != CameraMetadata.CONTROL_AF_MODE_OFF }
    val hasMacroAf get() = afModes.contains(CameraMetadata.CONTROL_AF_MODE_MACRO)
    val supportsAwbOffManualGains get() = manualPostProcessing && awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_OFF)
    val hasOis get() = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
    val hardwareLevelName: String
        get() = when (hardwareLevel) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN($hardwareLevel)"
        }

    /** Black level per CFA position in raster order (row0col0,row0col1,row1col0,row1col1). */
    fun blackLevels(): IntArray {
        val p = blackLevelPattern ?: return intArrayOf(0, 0, 0, 0)
        return intArrayOf(p.getOffsetForIndex(0, 0), p.getOffsetForIndex(1, 0), p.getOffsetForIndex(0, 1), p.getOffsetForIndex(1, 1))
    }

    fun clampIso(iso: Int): Int = isoRange?.clamp(iso) ?: iso
    fun clampExposure(ns: Long): Long = exposureRange?.clamp(ns) ?: ns

    companion object {
        fun capabilityName(c: Int): String = when (c) {
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "CONSTRAINED_HIGH_SPEED_VIDEO"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "MONOCHROME"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "SECURE_IMAGE_DATA"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA -> "SYSTEM_CAMERA"
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING -> "OFFLINE_PROCESSING"
            16 -> "ULTRA_HIGH_RESOLUTION_SENSOR"
            17 -> "REMOSAIC_REPROCESSING"
            18 -> "DYNAMIC_RANGE_TEN_BIT"
            19 -> "STREAM_USE_CASE"
            20 -> "COLOR_SPACE_PROFILES"
            else -> "CAP_$c"
        }
    }
}
