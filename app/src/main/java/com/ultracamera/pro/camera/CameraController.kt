package com.ultracamera.pro.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.ultracamera.imaging.YuvFrame
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

sealed class CamState {
    data object Closed : CamState()
    data object Opening : CamState()
    data object Ready : CamState()
    data class Error(val message: String, val recoverable: Boolean, val code: Int = 0) : CamState()
}

/** One still output stream of the capture session. */
data class StreamSpec(val format: Int, val size: Size, val maxRes: Boolean = false) {
    override fun toString() = "${formatName(format)} ${size.width}x${size.height}${if (maxRes) " [max-res mode]" else ""}"

    companion object {
        fun formatName(f: Int) = when (f) {
            ImageFormat.JPEG -> "JPEG"
            ImageFormat.YUV_420_888 -> "YUV"
            ImageFormat.RAW_SENSOR -> "RAW"
            ImageFormat.HEIC -> "HEIC"
            else -> "fmt$f"
        }
    }
}

data class SessionSpec(val previewSize: Size, val stills: List<StreamSpec>)

/** A finished frame: the capture result and whatever outputs it produced (already copied to heap). */
class CapturedFrame(
    val result: TotalCaptureResult,
    val jpeg: ByteArray? = null,
    val yuv: YuvFrame? = null,
    val raw: ShortArray? = null,
    val rawSize: Size? = null,
    val heic: ByteArray? = null,
)

/** Manual per-frame exposure for bracketing / night stacking. */
data class ExposureOverride(val exposureNs: Long, val iso: Int)

/**
 * Camera2 controller: device/session lifecycle with error recovery, repeating preview request built
 * from [CaptureSettings], semi-automatic exposure (shutter/ISO priority), and robust burst capture
 * that pairs images with their [TotalCaptureResult] by sensor timestamp.
 */
class CameraController(context: Context) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraThread = HandlerThread("camera").apply { start() }
    private val handler = Handler(cameraThread.looper)
    private val imageThread = HandlerThread("camera-images").apply { start() }
    private val imageHandler = Handler(imageThread.looper)
    private val executor = Executor { handler.post(it) }

    val catalog = LensCatalog(appContext)

    private val _state = MutableStateFlow<CamState>(CamState.Closed)
    val state: StateFlow<CamState> = _state
    private val _live = MutableStateFlow(LiveInfo())
    val live: StateFlow<LiveInfo> = _live

    @Volatile var caps: CameraCaps? = null; private set
    @Volatile var lens: Lens? = null; private set
    @Volatile var spec: SessionSpec? = null; private set
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var surfaceTexture: SurfaceTexture? = null
    private val readers = HashMap<StreamSpec, ImageReader>()
    private var whiteBalance: WhiteBalance? = null

    @Volatile var lastResult: TotalCaptureResult? = null; private set
    @Volatile private var lastAutoExposure: ExposureOverride? = null

    /** Values computed by the semi-auto loop when exactly one of ISO/shutter is manual. */
    @Volatile private var semiIso: Int = 100
    @Volatile private var semiExposure: Long = 16_666_666L

    @Volatile var settings = CaptureSettings(); private set
    @Volatile var jpegOrientation: Int = 0
    @Volatile var jpegQuality: Int = 97

    private var activeJob: CaptureJob? = null
    private val requestTargets = java.util.IdentityHashMap<CaptureRequest, Set<StreamSpec>>()
    private val jobLock = Any()

    // ------------------------------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    suspend fun open(lens: Lens, texture: SurfaceTexture, candidates: List<SessionSpec>) {
        closeInternal()
        _state.value = CamState.Opening
        this.lens = lens
        val c = catalog.caps(lens.cameraId)
        caps = c
        whiteBalance = WhiteBalance(c)
        surfaceTexture = texture
        val dev = suspendCancellableCoroutine<CameraDevice> { cont ->
            try {
                manager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        if (cont.isActive) cont.resume(camera) else camera.close()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Camera disconnected")
                        camera.close()
                        if (device === camera) device = null
                        if (cont.isActive) cont.resumeWithException(CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED))
                        _state.value = CamState.Error("disconnected", recoverable = true)
                        failActiveJob(IllegalStateException("Camera disconnected"))
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Camera error $error")
                        camera.close()
                        if (device === camera) device = null
                        if (cont.isActive) cont.resumeWithException(CameraAccessException(CameraAccessException.CAMERA_ERROR, "error $error"))
                        val recoverable = error != ERROR_CAMERA_DISABLED
                        _state.value = CamState.Error(errorName(error), recoverable, error)
                        failActiveJob(IllegalStateException("Camera error $error"))
                    }
                }, handler)
            } catch (e: Exception) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }
        var lastError: Exception? = null
        for (cand in candidates) {
            try {
                createSession(dev, cand)
                _state.value = CamState.Ready
                return
            } catch (e: Exception) {
                Log.w(TAG, "Session config failed for $cand: ${e.message}")
                lastError = e
                closeSessionOnly()
            }
        }
        _state.value = CamState.Error("session: ${lastError?.message}", recoverable = true)
        throw lastError ?: IllegalStateException("No session configuration supported")
    }

    /** Re-creates the capture session with a new set of outputs (device stays open). */
    suspend fun reconfigure(candidates: List<SessionSpec>) {
        val dev = device ?: throw IllegalStateException("Camera not open")
        closeSessionOnly()
        var lastError: Exception? = null
        for (cand in candidates) {
            try {
                createSession(dev, cand)
                _state.value = CamState.Ready
                return
            } catch (e: Exception) {
                Log.w(TAG, "Reconfigure failed for $cand: ${e.message}")
                lastError = e
                closeSessionOnly()
            }
        }
        _state.value = CamState.Error("session: ${lastError?.message}", recoverable = true)
        throw lastError ?: IllegalStateException("No session configuration supported")
    }

    private suspend fun createSession(dev: CameraDevice, s: SessionSpec) {
        val texture = surfaceTexture ?: throw IllegalStateException("No preview texture")
        texture.setDefaultBufferSize(s.previewSize.width, s.previewSize.height)
        val preview = Surface(texture)
        previewSurface = preview
        val outputs = ArrayList<OutputConfiguration>()
        val previewCfg = OutputConfiguration(preview)
        outputs += previewCfg
        for (st in s.stills) {
            val maxImages = when (st.format) {
                ImageFormat.YUV_420_888 -> if (st.maxRes) 2 else 5
                ImageFormat.RAW_SENSOR -> if (st.maxRes) 2 else 4
                else -> 3
            }
            val reader = ImageReader.newInstance(st.size.width, st.size.height, st.format, maxImages)
            reader.setOnImageAvailableListener({ r -> onImage(st, r) }, imageHandler)
            readers[st] = reader
            val cfg = OutputConfiguration(reader.surface)
            if (st.maxRes && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                cfg.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }
            outputs += cfg
        }
        if (s.stills.any { it.maxRes } && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            previewCfg.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_DEFAULT)
        }
        val sess = suspendCancellableCoroutine<CameraCaptureSession> { cont ->
            val cb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) { if (cont.isActive) cont.resume(session) }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Session configuration failed"))
                }
            }
            try {
                val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, cb)
                val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                config.sessionParameters = builder.build()
                val supported = try { dev.isSessionConfigurationSupported(config) } catch (e: Exception) { true }
                if (!supported) {
                    cont.resumeWithException(IllegalArgumentException("Unsupported stream combination"))
                } else dev.createCaptureSession(config)
            } catch (e: Exception) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }
        session = sess
        spec = s
        startRepeating()
    }

    fun close() {
        handler.post { closeInternal() }
    }

    private fun closeSessionOnly() {
        try { session?.stopRepeating() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        session = null
        for (r in readers.values) try { r.close() } catch (_: Exception) {}
        readers.clear()
        previewSurface?.release()
        previewSurface = null
    }

    private fun closeInternal() {
        failActiveJob(IllegalStateException("Camera closed"))
        closeSessionOnly()
        try { device?.close() } catch (_: Exception) {}
        device = null
        if (_state.value !is CamState.Error) _state.value = CamState.Closed
    }

    fun release() {
        closeInternal()
        cameraThread.quitSafely()
        imageThread.quitSafely()
    }

    val isReady get() = session != null && device != null

    // ------------------------------------------------------------------------------------------
    // Settings / repeating request
    // ------------------------------------------------------------------------------------------

    fun updateSettings(s: CaptureSettings) {
        val prev = settings
        // Seed semi-auto values from the last auto exposure when leaving full-auto.
        if (prev.isFullAuto && !s.isFullAuto) {
            lastAutoExposure?.let { semiIso = it.iso; semiExposure = it.exposureNs }
        }
        settings = s
        handler.post { startRepeating() }
    }

    private fun startRepeating() {
        val sess = session ?: return
        val dev = device ?: return
        val surf = previewSurface ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(surf)
            applySettings(b, forStill = false, override = null, maxRes = false)
            sess.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) {
            Log.w(TAG, "setRepeatingRequest failed: ${e.message}")
        }
    }

    /** Effective (exposure, iso) for the current manual/semi-auto settings. */
    fun manualExposure(): ExposureOverride? {
        val s = settings
        val c = caps ?: return null
        if (s.isFullAuto || !c.manualSensor) return null
        val iso = if (s.isoAuto) semiIso else s.iso
        val exp = if (s.shutterAuto) semiExposure else s.exposureNs
        return ExposureOverride(c.clampExposure(exp), c.clampIso(iso))
    }

    /** Latest metered auto exposure (from AE results), used for exposure planning. */
    fun meteredExposure(): ExposureOverride? = manualExposure() ?: lastAutoExposure

    private fun applySettings(b: CaptureRequest.Builder, forStill: Boolean, override: ExposureOverride?, maxRes: Boolean) {
        val c = caps ?: return
        val s = settings
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (maxRes && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
        }
        // Zoom.
        val zr = c.zoomRatioRange
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zr != null) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoomRatio.coerceIn(zr.lower, zr.upper))
        } else if (s.zoomRatio > 1.001f) {
            b.set(CaptureRequest.SCALER_CROP_REGION, cropForZoom(c.activeArray, s.zoomRatio.coerceAtMost(c.maxDigitalZoom)))
        }
        // Focus.
        when (s.focusMode) {
            FocusMode.MANUAL -> if (c.hasManualFocus) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDiopters.coerceIn(0f, c.minFocusDistance))
            }
            FocusMode.MACRO -> if (c.hasMacroAf) b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_MACRO)
            FocusMode.SINGLE -> if (c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO)) b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            FocusMode.CONTINUOUS -> {
                val mode = when {
                    s.afLocked && c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) -> CameraMetadata.CONTROL_AF_MODE_AUTO
                    c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    c.afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) -> CameraMetadata.CONTROL_AF_MODE_AUTO
                    else -> CameraMetadata.CONTROL_AF_MODE_OFF
                }
                b.set(CaptureRequest.CONTROL_AF_MODE, mode)
            }
        }
        val tp = s.touchPoint
        if (tp != null && c.maxAfRegions > 0 && s.focusMode != FocusMode.MANUAL) {
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region(c, tp, 0.12f, 1000)))
        }
        // Exposure.
        val manual = override ?: manualExposure()
        if (manual != null && c.manualSensor) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            var exp = manual.exposureNs
            var iso = manual.iso
            if (!forStill && exp > PREVIEW_MAX_EXPOSURE_NS) {
                // Keep the preview fluid: shorter exposure with proportionally higher gain.
                val k = exp.toDouble() / PREVIEW_MAX_EXPOSURE_NS
                exp = PREVIEW_MAX_EXPOSURE_NS
                iso = c.clampIso((iso * k).roundToInt())
            }
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            val minFd = 1_000_000_000L / 30
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, if (forStill) exp else minFd))
            when (s.flash) {
                FlashMode.TORCH -> b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                FlashMode.ON -> b.set(CaptureRequest.FLASH_MODE, if (forStill) CameraMetadata.FLASH_MODE_SINGLE else CameraMetadata.FLASH_MODE_OFF)
                else -> b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
            }
        } else {
            val aeMode = when {
                !c.flashAvailable -> CameraMetadata.CONTROL_AE_MODE_ON
                s.flash == FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                s.flash == FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            b.set(CaptureRequest.FLASH_MODE, if (s.flash == FlashMode.TORCH && c.flashAvailable) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
            val step = c.evStep.toFloat()
            if (step > 0f) {
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (s.ev / step).roundToInt().coerceIn(c.evRange.lower, c.evRange.upper))
            }
            b.set(CaptureRequest.CONTROL_AE_LOCK, s.aeLock)
            if (c.maxAeRegions > 0) {
                when (s.metering) {
                    Metering.SPOT -> b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region(c, tp ?: PointF(0.5f, 0.5f), 0.06f, 1000)))
                    Metering.CENTER -> b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region(c, tp ?: PointF(0.5f, 0.5f), 0.3f, 1000)))
                    Metering.MATRIX -> if (tp != null) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region(c, tp, 0.2f, 600)))
                }
            }
            // Prefer stable, low-noise frame rates for stills.
            pickAeFpsRange(c)?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }
        // White balance.
        when (s.wbMode) {
            WbMode.KELVIN -> {
                val wb = whiteBalance
                if (c.supportsAwbOffManualGains && wb != null) {
                    b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                    b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                    val auto = lastResult?.get(CaptureResult.COLOR_CORRECTION_GAINS)
                    b.set(CaptureRequest.COLOR_CORRECTION_GAINS, wb.gainsFor(s.kelvin, s.tint, auto))
                    (lastAwbTransform ?: lastResult?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM))?.let {
                        b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it)
                    }
                } else b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            }
            else -> {
                val mode = when (s.wbMode) {
                    WbMode.DAYLIGHT -> CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT
                    WbMode.CLOUDY -> CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                    WbMode.SHADE -> CameraMetadata.CONTROL_AWB_MODE_SHADE
                    WbMode.INCANDESCENT -> CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT
                    WbMode.FLUORESCENT -> CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT
                    else -> CameraMetadata.CONTROL_AWB_MODE_AUTO
                }
                b.set(CaptureRequest.CONTROL_AWB_MODE, if (c.awbModes.contains(mode)) mode else CameraMetadata.CONTROL_AWB_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AWB_LOCK, s.awbLock)
            }
        }
        // Stabilization.
        if (c.hasOis) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (s.ois) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        }
        // ISP processing quality.
        if (forStill) {
            if (s.highQualityIsp) {
                pick(c.nrModes, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY, CameraMetadata.NOISE_REDUCTION_MODE_FAST)?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            } else {
                pick(c.nrModes, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL, CameraMetadata.NOISE_REDUCTION_MODE_FAST)?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            }
            if (s.minimalIspSharpening) {
                pick(c.edgeModes, CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST)?.let { b.set(CaptureRequest.EDGE_MODE, it) }
            } else {
                pick(c.edgeModes, CameraMetadata.EDGE_MODE_HIGH_QUALITY, CameraMetadata.EDGE_MODE_FAST)?.let { b.set(CaptureRequest.EDGE_MODE, it) }
            }
            b.set(CaptureRequest.JPEG_QUALITY, jpegQuality.toByte())
            b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            if (c.hasCap(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }
        } else {
            pick(c.nrModes, CameraMetadata.NOISE_REDUCTION_MODE_FAST)?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            pick(c.edgeModes, CameraMetadata.EDGE_MODE_FAST)?.let { b.set(CaptureRequest.EDGE_MODE, it) }
        }
        if (s.faceDetection && c.faceDetectModes.contains(CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)) {
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE)
        }
    }

    private var lastAwbTransform: ColorSpaceTransform? = null

    private fun pick(avail: IntArray, vararg prefs: Int): Int? = prefs.firstOrNull { avail.contains(it) }

    private fun pickAeFpsRange(c: CameraCaps): Range<Int>? {
        val ranges = c.chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        // Widest range ending at 30 fps lets AE use long exposures in low light.
        return ranges.filter { it.upper == 30 }.minByOrNull { it.lower } ?: ranges.maxByOrNull { it.upper }
    }

    private fun cropForZoom(active: Rect, zoom: Float): Rect {
        val w = (active.width() / zoom).toInt()
        val h = (active.height() / zoom).toInt()
        val l = active.left + (active.width() - w) / 2
        val t = active.top + (active.height() - h) / 2
        return Rect(l, t, l + w, t + h)
    }

    /** Metering region around a normalized sensor point. */
    private fun region(c: CameraCaps, p: PointF, size: Float, weight: Int): MeteringRectangle {
        val a = c.activeArray
        val useZoomRatio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && c.zoomRatioRange != null
        // With CONTROL_ZOOM_RATIO, region coordinates are relative to the zoomed field of view.
        val z = if (useZoomRatio) 1f else settings.zoomRatio.coerceAtLeast(1f)
        val cx = a.width() * (0.5f + (p.x - 0.5f) / z)
        val cy = a.height() * (0.5f + (p.y - 0.5f) / z)
        val hw = a.width() * size / 2 / z
        val hh = a.height() * size / 2 / z
        val l = (cx - hw).toInt().coerceIn(0, a.width() - 2)
        val t = (cy - hh).toInt().coerceIn(0, a.height() - 2)
        val r = (cx + hw).toInt().coerceIn(l + 1, a.width() - 1)
        val bt = (cy + hh).toInt().coerceIn(t + 1, a.height() - 1)
        return MeteringRectangle(l, t, r - l, bt - t, weight)
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            lastResult = result
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            val aeMode = result.get(CaptureResult.CONTROL_AE_MODE)
            if (aeMode != null && aeMode != CameraMetadata.CONTROL_AE_MODE_OFF && exp > 0 && iso > 0) {
                lastAutoExposure = ExposureOverride(exp, iso)
            }
            val awbMode = result.get(CaptureResult.CONTROL_AWB_MODE)
            if (awbMode != null && awbMode != CameraMetadata.CONTROL_AWB_MODE_OFF) {
                result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { lastAwbTransform = it }
            }
            val gains: RggbChannelVector? = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
            val kelvin = if (gains != null && awbMode != CameraMetadata.CONTROL_AWB_MODE_OFF) {
                whiteBalance?.estimateKelvin(gains) ?: 0
            } else settings.kelvin
            _live.value = LiveInfo(
                iso = iso,
                exposureNs = exp,
                focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
                aperture = result.get(CaptureResult.LENS_APERTURE) ?: (caps?.aperture ?: 0f),
                focalLength = result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: (caps?.focalLength ?: 0f),
                afState = result.get(CaptureResult.CONTROL_AF_STATE) ?: 0,
                aeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: 0,
                awbState = result.get(CaptureResult.CONTROL_AWB_STATE) ?: 0,
                estimatedKelvin = kelvin,
                zoomRatio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f else settings.zoomRatio,
                frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L,
                faces = result.get(CaptureResult.STATISTICS_FACES)?.size ?: 0,
                activePhysicalId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null,
            )
        }
    }

    /**
     * Semi-auto exposure loop (shutter or ISO priority): drives the free parameter so that the
     * preview's metered mean luma reaches mid-grey, adjusted by EV compensation.
     * @param meanLuma gamma-encoded mean preview luma 0..255 (metering-weighted).
     */
    fun onPreviewMeter(meanLuma: Float) {
        val s = settings
        val c = caps ?: return
        if (s.isFullAuto || s.isFullManual || !c.manualSensor || s.aeLock) return
        val target = 118f * 2f.pow(s.ev * 0.45f)
        val m = meanLuma.coerceIn(1f, 254f)
        // Convert gamma-domain ratio to a linear exposure ratio; damped.
        var k = (target / m).toDouble().pow(2.2).toFloat()
        k = k.coerceIn(0.6f, 1.6f)
        if (k in 0.94f..1.06f) return
        if (s.isoAuto) {
            val newIso = c.clampIso((semiIso * k).roundToInt())
            if (newIso != semiIso) { semiIso = newIso; handler.post { startRepeating() } }
        } else {
            val newExp = c.clampExposure((semiExposure * k).toLong())
            if (newExp != semiExposure) { semiExposure = newExp; handler.post { startRepeating() } }
        }
    }

    // ------------------------------------------------------------------------------------------
    // AF / AE triggers
    // ------------------------------------------------------------------------------------------

    /** Triggers a one-shot AF scan at the current regions (tap-to-focus). */
    fun triggerAutofocus() {
        val sess = session ?: return
        val dev = device ?: return
        val surf = previewSurface ?: return
        val c = caps ?: return
        if (!c.hasAutoFocus || settings.focusMode == FocusMode.MANUAL) return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(surf)
            applySettings(b, false, null, false)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            sess.capture(b.build(), null, handler)
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO.takeIf { c.afModes.contains(it) }
                ?: CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            sess.capture(b.build(), null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "AF trigger failed: ${e.message}")
        }
    }

    /** Runs the AE precapture sequence (needed for flash) and waits for convergence. */
    suspend fun precaptureIfNeeded() {
        val s = settings
        val c = caps ?: return
        if (!c.flashAvailable || !(s.flash == FlashMode.AUTO || s.flash == FlashMode.ON) || !s.isFullAuto) return
        val sess = session ?: return
        val dev = device ?: return
        val surf = previewSurface ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(surf)
            applySettings(b, false, null, false)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            sess.capture(b.build(), null, handler)
            withTimeout(1500) {
                while (true) {
                    val st = lastResult?.get(CaptureResult.CONTROL_AE_STATE)
                    if (st == CameraMetadata.CONTROL_AE_STATE_CONVERGED || st == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED ||
                        st == CameraMetadata.CONTROL_AE_STATE_LOCKED) break
                    kotlinx.coroutines.delay(30)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Precapture: ${e.message}")
        }
    }

    // ------------------------------------------------------------------------------------------
    // Still capture
    // ------------------------------------------------------------------------------------------

    /**
     * Builds a still request targeting [targets] (must be streams of the current session).
     * [override] forces manual exposure for this frame (bracketing / stacking).
     */
    fun buildStill(targets: List<StreamSpec>, override: ExposureOverride? = null, aeCompensationEv: Float? = null): CaptureRequest {
        val dev = device ?: throw IllegalStateException("Camera not open")
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        for (t in targets) b.addTarget(readers[t]?.surface ?: throw IllegalArgumentException("No stream $t"))
        val maxRes = targets.any { it.maxRes }
        applySettings(b, forStill = true, override = override, maxRes = maxRes)
        if (aeCompensationEv != null && override == null) {
            val c = caps
            val step = c?.evStep?.toFloat() ?: 0f
            if (step > 0f) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                (aeCompensationEv / step).roundToInt().coerceIn(c!!.evRange.lower, c.evRange.upper))
        }
        b.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
        val req = b.build()
        synchronized(requestTargets) {
            if (requestTargets.size > 256) requestTargets.clear()
            requestTargets[req] = targets.toSet()
        }
        return req
    }

    fun stream(format: Int): StreamSpec? = spec?.stills?.firstOrNull { it.format == format }

    /**
     * Captures [requests] as a burst and returns one [CapturedFrame] per successful request, in order.
     * [onProgress] is called with the number of frames completed.
     */
    suspend fun capture(
        requests: List<CaptureRequest>,
        timeoutMs: Long,
        onProgress: (Int) -> Unit = {},
        burst: Boolean = true,
    ): List<CapturedFrame> {
        val sess = session ?: throw IllegalStateException("Session not ready")
        val expectedPerRequest = synchronized(requestTargets) {
            requests.map { req -> requestTargets.remove(req) ?: throw IllegalArgumentException("Request not built by buildStill") }
        }
        return withTimeout(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val job = CaptureJob(requests.size, expectedPerRequest, cont, onProgress)
                synchronized(jobLock) {
                    activeJob?.fail(IllegalStateException("Superseded"))
                    activeJob = job
                }
                cont.invokeOnCancellation { synchronized(jobLock) { if (activeJob === job) activeJob = null } }
                val cb = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        val idx = requests.indexOfFirst { it === request }
                        job.onResult(if (idx >= 0) idx else job.nextResultIndex(), result)
                    }

                    override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                        Log.w(TAG, "Capture failed reason=${failure.reason}")
                        val idx = requests.indexOfFirst { it === request }
                        job.onFailed(if (idx >= 0) idx else job.nextResultIndex())
                    }
                }
                try {
                    if (burst && requests.size > 1) sess.captureBurst(requests, cb, handler)
                    else for (r in requests) sess.capture(r, cb, handler)
                } catch (e: Exception) {
                    job.fail(e)
                }
            }
        }.also { synchronized(jobLock) { activeJob = null } }
    }

    private fun onImage(st: StreamSpec, reader: ImageReader) {
        val img = try { reader.acquireNextImage() } catch (e: Exception) { null } ?: return
        try {
            val job = synchronized(jobLock) { activeJob }
            if (job == null) return
            val ts = img.timestamp
            val payload: Any = when (st.format) {
                ImageFormat.YUV_420_888 -> ImageUtils.yuvToFrame(img)
                ImageFormat.RAW_SENSOR -> ImageUtils.rawToShorts(img) to Size(img.width, img.height)
                else -> ImageUtils.jpegBytes(img)
            }
            job.onImage(st, ts, payload)
        } catch (e: OutOfMemoryError) {
            synchronized(jobLock) { activeJob }?.fail(RuntimeException("Out of memory while copying frame", e))
        } catch (e: Exception) {
            Log.w(TAG, "Image copy failed: ${e.message}")
        } finally {
            img.close()
        }
    }

    private fun failActiveJob(e: Exception) {
        synchronized(jobLock) { activeJob?.fail(e); activeJob = null }
    }

    /** Pairs results and images by sensor timestamp. */
    private class CaptureJob(
        val count: Int,
        val expected: List<Set<StreamSpec>>,
        val cont: CancellableContinuation<List<CapturedFrame>>,
        val onProgress: (Int) -> Unit,
    ) {
        private val results = arrayOfNulls<TotalCaptureResult>(count)
        private val failed = BooleanArray(count)
        private val images = HashMap<Long, HashMap<StreamSpec, Any>>()
        private var resultCounter = 0
        private var done = false

        @Synchronized fun nextResultIndex(): Int = (resultCounter).coerceAtMost(count - 1)

        @Synchronized fun onResult(idx: Int, r: TotalCaptureResult) {
            if (done) return
            results[idx] = r
            resultCounter++
            check()
        }

        @Synchronized fun onFailed(idx: Int) {
            if (done) return
            failed[idx] = true
            resultCounter++
            check()
        }

        @Synchronized fun onImage(st: StreamSpec, ts: Long, payload: Any) {
            if (done) return
            images.getOrPut(ts) { HashMap() }[st] = payload
            check()
        }

        @Synchronized fun fail(e: Throwable) {
            if (done) return
            done = true
            if (cont.isActive) cont.resumeWithException(e)
        }

        private fun check() {
            var complete = 0
            for (i in 0 until count) {
                if (failed[i]) { complete++; continue }
                val r = results[i] ?: continue
                val ts = r.get(CaptureResult.SENSOR_TIMESTAMP) ?: continue
                val imgs = images[ts] ?: continue
                if (imgs.keys.containsAll(expected[i])) complete++
            }
            onProgress(complete)
            if (complete < count) return
            done = true
            val out = ArrayList<CapturedFrame>()
            for (i in 0 until count) {
                if (failed[i]) continue
                val r = results[i]!!
                val imgs = images[r.get(CaptureResult.SENSOR_TIMESTAMP)!!]!!
                var jpeg: ByteArray? = null
                var heic: ByteArray? = null
                var yuv: YuvFrame? = null
                var raw: ShortArray? = null
                var rawSize: Size? = null
                for ((st, p) in imgs) {
                    when (st.format) {
                        ImageFormat.JPEG -> jpeg = p as ByteArray
                        ImageFormat.YUV_420_888 -> yuv = p as YuvFrame
                        ImageFormat.RAW_SENSOR -> { @Suppress("UNCHECKED_CAST") val pr = p as Pair<ShortArray, Size>; raw = pr.first; rawSize = pr.second }
                        else -> heic = p as ByteArray
                    }
                }
                out += CapturedFrame(r, jpeg, yuv, raw, rawSize, heic)
            }
            images.clear()
            if (out.isEmpty()) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException("All frames failed"))
            } else if (cont.isActive) cont.resume(out)
        }
    }

    companion object {
        private const val TAG = "CameraController"
        const val PREVIEW_MAX_EXPOSURE_NS = 1_000_000_000L / 15

        fun errorName(e: Int) = when (e) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "in use"
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "max cameras in use"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "disabled by policy"
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "device error"
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "service error"
            else -> "error $e"
        }

        /** Maps a normalized point on the portrait preview to normalized sensor coordinates. */
        fun viewToSensor(vx: Float, vy: Float, sensorOrientation: Int, front: Boolean): PointF {
            val x = if (front) 1f - vx else vx
            return when ((sensorOrientation + 360) % 360) {
                90 -> PointF(vy, 1f - x)
                270 -> PointF(1f - vy, x)
                180 -> PointF(1f - x, 1f - vy)
                else -> PointF(x, vy)
            }
        }

        fun sensorToView(sx: Float, sy: Float, sensorOrientation: Int, front: Boolean): PointF {
            val p = when ((sensorOrientation + 360) % 360) {
                90 -> PointF(1f - sy, sx)
                270 -> PointF(sy, 1f - sx)
                180 -> PointF(1f - sx, 1f - sy)
                else -> PointF(sx, sy)
            }
            if (front) p.x = 1f - p.x
            return p
        }
    }
}

