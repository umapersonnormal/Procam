package com.ultracamera.pro.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ultracamera.imaging.ColorProfile
import com.ultracamera.pro.R
import com.ultracamera.pro.UltraCameraApp
import com.ultracamera.pro.camera.CamState
import com.ultracamera.pro.camera.CameraController
import com.ultracamera.pro.camera.CaptureSettings
import com.ultracamera.pro.camera.FlashMode
import com.ultracamera.pro.camera.FocusMode
import com.ultracamera.pro.camera.Lens
import com.ultracamera.pro.capture.Acquisition
import com.ultracamera.pro.capture.CaptureConfig
import com.ultracamera.pro.capture.CaptureConfigurator
import com.ultracamera.pro.capture.SceneStats
import com.ultracamera.pro.capture.ShootingMode
import com.ultracamera.pro.capture.ShotExecutor
import com.ultracamera.pro.capture.ShotUi
import com.ultracamera.pro.sensors.MotionSensors
import com.ultracamera.pro.sensors.ThermalGovernor
import com.ultracamera.pro.settings.AppSettings
import com.ultracamera.pro.settings.GridType
import com.ultracamera.pro.settings.OutputFormat
import com.ultracamera.pro.settings.ResolutionChoice
import com.ultracamera.pro.ui.gallery.GalleryActivity
import com.ultracamera.pro.ui.gallery.ViewerActivity
import com.ultracamera.pro.ui.settings.SettingsActivity
import com.ultracamera.pro.ui.views.AutoFitTextureView
import com.ultracamera.pro.ui.views.HistogramView
import com.ultracamera.pro.ui.views.ModeSelectorView
import com.ultracamera.pro.ui.views.OverlayView
import com.ultracamera.pro.ui.views.ShutterButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.roundToInt

class CameraActivity : AppCompatActivity(), ShotUi {

    private lateinit var settings: AppSettings
    private lateinit var camera: CameraController
    private lateinit var executor: ShotExecutor
    private lateinit var motion: MotionSensors
    private lateinit var thermal: ThermalGovernor
    private lateinit var analyzer: PreviewAnalyzer
    private lateinit var pro: ProControls
    private var sound: MediaActionSound? = null

    private lateinit var preview: AutoFitTextureView
    private lateinit var overlay: OverlayView
    private lateinit var histogram: HistogramView
    private lateinit var shutter: ShutterButton
    private lateinit var thumb: ImageView
    private lateinit var thumbProgress: ProgressBar
    private lateinit var modeSelector: ModeSelectorView
    private lateinit var lensRow: LinearLayout
    private lateinit var zoomSlider: SeekBar
    private lateinit var tvInfo: TextView
    private lateinit var tvMessage: TextView
    private lateinit var tvProcessing: TextView
    private lateinit var tvCountdown: TextView
    private lateinit var tvZoom: TextView
    private lateinit var tvModeHint: TextView
    private lateinit var flashOverlay: View

    private val modes = ShootingMode.entries
    private var mode = ShootingMode.AUTO
    private var lenses: List<Lens> = emptyList()
    private var lens: Lens? = null
    private var useFront = false
    private var config: CaptureConfig? = null
    private var captureSettings = CaptureSettings()
    private var sceneStats = SceneStats()
    private var deviceOrientation = 0
    private var shotJob: Job? = null
    private var openJob: Job? = null
    private var panorama: ShotExecutor.PanoramaSession? = null
    @Volatile private var shutterHeld = false
    private var reopenAttempts = 0
    private var shownLimitation: String? = null
    private var lastShownError: String? = null
    private var lastShownInfo: String? = null

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { findViewById<View>(R.id.permission_panel).visibility = View.GONE; startCameraIfReady() }
        else showPermissionPanel()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val app = application as UltraCameraApp
        settings = app.settings
        camera = CameraController(this)
        motion = MotionSensors(this)
        thermal = ThermalGovernor(this) { settings.thermalProtection }
        executor = ShotExecutor(camera, app.processing, settings, motion, thermal)
        bindViews()
        mode = ShootingMode.fromId(settings.lastMode)
        setupModeSelector()
        setupTopBar()
        setupShutter()
        setupPreviewGestures()
        pro = ProControls(this, findViewById(R.id.pro_params), findViewById(R.id.dial_row), findViewById(R.id.dial),
            findViewById(R.id.btn_dial_auto), { captureSettings }, { applySettings(it) }, { showMessage(it) })
        analyzer = PreviewAnalyzer(preview) { r ->
            sceneStats = r.stats
            if (histogram.visibility == View.VISIBLE) histogram.setHistograms(r.histY, r.histR, r.histG, r.histB)
            overlay.setAnalysisOverlays(r.zebra, r.peaking)
            camera.onPreviewMeter(r.meteredLuma)
        }
        motion.listener = { overlay.setLevel(motion.rollDeg, motion.pitchDeg) }
        observeState()
        orientationListener.enable()
    }

    private fun bindViews() {
        preview = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        histogram = findViewById(R.id.histogram)
        shutter = findViewById(R.id.shutter)
        thumb = findViewById(R.id.thumb)
        thumbProgress = findViewById(R.id.thumb_progress)
        modeSelector = findViewById(R.id.mode_selector)
        lensRow = findViewById(R.id.lens_row)
        zoomSlider = findViewById(R.id.zoom_slider)
        tvInfo = findViewById(R.id.tv_info)
        tvMessage = findViewById(R.id.tv_message)
        tvProcessing = findViewById(R.id.tv_processing)
        tvCountdown = findViewById(R.id.tv_countdown)
        tvZoom = findViewById(R.id.tv_zoom)
        tvModeHint = findViewById(R.id.tv_mode_hint)
        flashOverlay = findViewById(R.id.flash_overlay)
        findViewById<View>(R.id.btn_grant).setOnClickListener {
            if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) || !permissionAsked) {
                permissionAsked = true
                permissionLauncher.launch(Manifest.permission.CAMERA)
            } else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
        thumb.setOnClickListener {
            val last = (application as UltraCameraApp).processing.state.value.lastSaved
            if (last != null) startActivity(Intent(this, ViewerActivity::class.java).setData(last.uri))
            else startActivity(Intent(this, GalleryActivity::class.java))
        }
        thumb.setOnLongClickListener { startActivity(Intent(this, GalleryActivity::class.java)); true }
        findViewById<View>(R.id.btn_flip).setOnClickListener { flipCamera() }
        zoomSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val r = zoomRange()
                val z = exp(ln(r.first) + (ln(r.second) - ln(r.first)) * p / 1000f)
                setZoom(z)
            }
            override fun onStartTrackingTouch(sb: SeekBar) { zoomSlider.removeCallbacks(hideZoom) }
            override fun onStopTrackingTouch(sb: SeekBar) { zoomSlider.postDelayed(hideZoom, 2500) }
        })
    }

    private var permissionAsked = false

    // ------------------------------------------------------------------------------------------
    // Lifecycle

    override fun onResume() {
        super.onResume()
        refreshFromSettings()
        motion.start()
        thermal.start()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!permissionAsked) { permissionAsked = true; permissionLauncher.launch(Manifest.permission.CAMERA) } else showPermissionPanel()
            return
        }
        if (settings.shutterSound) sound = MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }
        startCameraIfReady()
    }

    override fun onPause() {
        shotJob?.cancel()
        panorama?.running = false
        openJob?.cancel()
        analyzer.stop()
        camera.close()
        motion.stop()
        thermal.stop()
        sound?.release()
        sound = null
        super.onPause()
    }

    override fun onDestroy() {
        orientationListener.disable()
        analyzer.release()
        camera.release()
        super.onDestroy()
    }

    private fun showPermissionPanel() {
        findViewById<View>(R.id.permission_panel).visibility = View.VISIBLE
    }

    private fun startCameraIfReady() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        if (preview.isAvailable) openCamera() else preview.surfaceTextureListener = textureListener
    }

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { openCamera() }
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    }

    // ------------------------------------------------------------------------------------------
    // Camera open / configuration

    private fun openCamera(reconfigureOnly: Boolean = false) {
        openJob?.cancel()
        openJob = lifecycleScope.launch {
            try {
                if (lenses.isEmpty()) lenses = camera.catalog.lenses()
                if (lenses.isEmpty()) { showMessage("Nenhuma câmera disponível"); return@launch }
                val target = pickLens()
                val caps = camera.catalog.caps(target.cameraId)
                val cfg = CaptureConfigurator(caps).configure(mode, settings.format, settings.resolution)
                config = cfg
                executor.config = cfg
                camera.jpegQuality = if (settings.format == OutputFormat.JPEG_MAX) 100 else settings.jpegQuality
                val sameDevice = camera.isReady && camera.lens?.cameraId == target.cameraId
                if (reconfigureOnly && sameDevice) camera.reconfigure(cfg.candidates)
                else camera.open(target, preview.surfaceTexture ?: return@launch, cfg.candidates)
                lens = target
                val previewSize = camera.spec?.previewSize ?: cfg.candidates.first().previewSize
                // Preview buffers are in sensor orientation; in portrait the view is rotated.
                val rotated = caps.sensorOrientation % 180 == 90
                if (rotated) preview.setAspectRatio(previewSize.height, previewSize.width) else preview.setAspectRatio(previewSize.width, previewSize.height)
                pro.setCaps(caps)
                applyModeDefaults(target)
                buildLensRow()
                updateJpegOrientation()
                analyzer.start()
                reopenAttempts = 0
                updateInfo()
                val actual = camera.spec?.stills?.joinToString { it.toString() } ?: ""
                tvModeHint.text = modeHint() + if (actual.isNotEmpty()) "  ·  $actual" else ""
                cfg.limitation?.let { if (it != shownLimitation) { shownLimitation = it; showMessage(it, 5000) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                showPermissionPanel()
            } catch (e: Exception) {
                showMessage(getString(R.string.camera_error, e.message ?: e.javaClass.simpleName))
                scheduleReopen()
            }
        }
    }

    private fun scheduleReopen() {
        if (reopenAttempts >= 4 || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        reopenAttempts++
        lifecycleScope.launch {
            showMessage(getString(R.string.camera_reconnecting))
            delay(600L * reopenAttempts)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) openCamera()
        }
    }

    private fun pickLens(): Lens {
        val candidates = lenses.filter { it.isFront == useFront }.ifEmpty { lenses }
        val cur = lens
        if (cur != null && cur.isFront == useFront && candidates.contains(cur) && mode != ShootingMode.MACRO) return cur
        if (mode == ShootingMode.MACRO && !useFront) {
            // Closest-focusing back lens.
            val best = candidates.filter { it.zoomRatio == null }.maxByOrNull { camera.catalog.caps(it.cameraId).minFocusDistance }
            if (best != null) return best
        }
        return candidates.firstOrNull { abs(it.magnification - 1f) < 0.05f } ?: candidates.first()
    }

    /** Mode-specific defaults applied to the capture settings when entering a mode. */
    private fun applyModeDefaults(l: Lens) {
        var s = captureSettings.copy(
            flash = FlashMode.entries[settings.flashMode.coerceIn(0, 3)],
            touchPoint = null, aeLock = false, afLocked = false,
            faceDetection = mode == ShootingMode.PORTRAIT || mode == ShootingMode.AUTO,
            highQualityIsp = true,
            minimalIspSharpening = mode == ShootingMode.PRO_RAW,
        )
        if (!mode.showsProControls) {
            s = s.copy(isoAuto = true, shutterAuto = true, focusMode = if (mode == ShootingMode.MACRO) FocusMode.MACRO else FocusMode.CONTINUOUS)
        }
        if (s.focusMode == FocusMode.MACRO && !camera.catalog.caps(l.cameraId).hasMacroAf) s = s.copy(focusMode = FocusMode.CONTINUOUS)
        val baseZoom = l.zoomRatio ?: 1f
        s = s.copy(zoomRatio = when {
            mode == ShootingMode.PORTRAIT && !useFront && l.zoomRatio == null -> zoomRange().let { r -> 2f.coerceIn(r.first, r.second) }
            else -> baseZoom
        })
        applySettings(s)
        val showPro = mode.showsProControls
        findViewById<View>(R.id.pro_panel).visibility = if (showPro) View.VISIBLE else View.GONE
        histogram.visibility = if (showPro || settings.showHistogram && mode != ShootingMode.AUTO) View.VISIBLE else View.GONE
        analyzer.peakingEnabled = settings.focusPeaking && s.focusMode == FocusMode.MANUAL
    }

    private fun applySettings(s: CaptureSettings) {
        captureSettings = s
        camera.updateSettings(s)
        analyzer.metering = s.metering
        analyzer.peakingEnabled = settings.focusPeaking && s.focusMode == FocusMode.MANUAL
        overlay.lockText = when {
            s.aeLock && s.afLocked -> getString(R.string.ae_af_locked)
            s.aeLock -> "AE bloqueado"
            s.afLocked -> "AF bloqueado"
            else -> null
        }
        pro.refresh(null)
        updateZoomLabel()
    }

    private fun refreshFromSettings() {
        overlay.grid = settings.grid
        overlay.showLevel = settings.showLevel
        analyzer.zebraEnabled = settings.zebra
        analyzer.zebraThreshold = (settings.zebraThreshold * 255 / 100).coerceIn(200, 255)
        updateTopBar()
    }

    // ------------------------------------------------------------------------------------------
    // Modes

    private fun setupModeSelector() {
        modeSelector.setModes(modes.map { getString(it.label) }, modes.indexOf(mode))
        modeSelector.onSelected = { i -> switchMode(modes[i]) }
    }

    private fun switchMode(m: ShootingMode) {
        if (m == mode) return
        shotJob?.cancel()
        panorama?.running = false
        panorama = null
        val prev = mode
        mode = m
        settings.lastMode = m.id
        shutter.accent = if (m == ShootingMode.NIGHT || m == ShootingMode.ASTRO) 0xFFFFD54F.toInt() else 0xFFFFFFFF.toInt()
        val needsDevice = m == ShootingMode.MACRO || prev == ShootingMode.MACRO
        openCamera(reconfigureOnly = !needsDevice)
        updateTopBar()
    }

    private fun modeHint(): String = when (mode) {
        ShootingMode.AUTO -> "Multiquadro inteligente: HDR/noite automáticos"
        ShootingMode.PRO -> "Toque longo em WB/FOCO para predefinições"
        ShootingMode.PRO_RAW -> if (camera.caps?.supportsRaw == true) "DNG ${settings.rawStackFrames}x" else getString(R.string.raw_not_supported)
        ShootingMode.HDR -> "Bracketing ${settings.hdrBrackets} exposições + fusão"
        ShootingMode.NIGHT -> "Empilhamento ${settings.nightFrames} quadros"
        ShootingMode.PORTRAIT -> "Desfoque de fundo ${(settings.portraitBlur * 100).roundToInt()}%"
        ShootingMode.LANDSCAPE -> "Multiquadro + realce de paisagem"
        ShootingMode.MACRO -> "Lente de foco mais próximo"
        ShootingMode.PANORAMA -> getString(R.string.panorama_hint)
        ShootingMode.LONG_EXPOSURE -> "${settings.longExposureSeconds}s · " + if (settings.longExposureTrails) "rastros de luz" else "suavização de movimento"
        ShootingMode.ASTRO -> "Use tripé · foco no infinito"
        ShootingMode.SPORTS -> "Obturador rápido · segure para rajada"
        ShootingMode.HIGH_RES -> "Resolução máxima do sensor"
        ShootingMode.SR_8K -> "${settings.srFrames} quadros → 7680×4320 (ampliado)"
        ShootingMode.SEQUENCE -> "${settings.sequenceCount} fotos" + if (settings.sequenceIntervalMs > 0) " a cada ${settings.sequenceIntervalMs / 1000f}s" else " em rajada"
    }

    // ------------------------------------------------------------------------------------------
    // Lenses & zoom

    private fun buildLensRow() {
        lensRow.removeAllViews()
        val list = lenses.filter { it.isFront == useFront }
        if (list.size <= 1) { lensRow.visibility = View.GONE; return }
        lensRow.visibility = View.VISIBLE
        for (l in list) {
            val tv = TextView(this).apply {
                text = l.label
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setPadding(26, 14, 26, 14)
                isSelected = l == lens
                if (isSelected) setTextColor(ContextCompat.getColor(context, R.color.accent))
                setOnClickListener { selectLens(l) }
                setOnLongClickListener { showZoomSlider(); true }
            }
            lensRow.addView(tv)
        }
    }

    private fun selectLens(l: Lens) {
        val cur = lens
        if (cur != null && l.cameraId == cur.cameraId && l.zoomRatio != null) {
            lens = l
            setZoom(l.zoomRatio)
            buildLensRow()
        } else if (cur != null && l.cameraId == cur.cameraId && l.zoomRatio == null) {
            lens = l
            setZoom(1f)
            buildLensRow()
        } else {
            lens = l
            openCamera()
        }
        updateInfo()
    }

    private fun zoomRange(): Pair<Float, Float> {
        val c = camera.caps ?: return 1f to 1f
        val zr = c.zoomRatioRange
        return if (zr != null) zr.lower to zr.upper else 1f to c.maxDigitalZoom
    }

    private fun setZoom(z: Float) {
        val r = zoomRange()
        applySettings(captureSettings.copy(zoomRatio = z.coerceIn(r.first, r.second)))
        tvZoom.visibility = View.VISIBLE
        tvZoom.removeCallbacks(hideZoomLabel)
        tvZoom.postDelayed(hideZoomLabel, 1500)
    }

    private fun updateZoomLabel() {
        val base = lens?.let { if (it.zoomRatio != null) 1f else it.magnification } ?: 1f
        tvZoom.text = String.format(java.util.Locale.US, "%.1fx", captureSettings.zoomRatio * base)
        val r = zoomRange()
        if (r.second > r.first) {
            zoomSlider.progress = ((ln(captureSettings.zoomRatio) - ln(r.first)) / (ln(r.second) - ln(r.first)) * 1000).roundToInt()
        }
    }

    private val hideZoomLabel = Runnable { tvZoom.visibility = View.GONE }
    private val hideZoom = Runnable { zoomSlider.visibility = View.GONE }

    private fun showZoomSlider() {
        zoomSlider.visibility = View.VISIBLE
        zoomSlider.removeCallbacks(hideZoom)
        zoomSlider.postDelayed(hideZoom, 3000)
    }

    private fun flipCamera() {
        if (lenses.none { it.isFront } && !useFront) { showMessage("Sem câmera frontal"); return }
        useFront = !useFront
        lens = null
        openCamera()
        findViewById<View>(R.id.btn_flip).animate().rotationBy(180f).setDuration(250).start()
    }

    // ------------------------------------------------------------------------------------------
    // Gestures on the preview

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPreviewGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                setZoom(captureSettings.zoomRatio * d.scaleFactor)
                showZoomSlider()
                return true
            }
        })
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean { tapFocus(e.x, e.y, lock = false); return true }
            override fun onLongPress(e: MotionEvent) { tapFocus(e.x, e.y, lock = true) }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                applySettings(captureSettings.copy(touchPoint = null, aeLock = false, afLocked = false))
                overlay.hideFocus()
                analyzer.meterPoint = null
                return true
            }
        })
        overlay.setOnTouchListener { _, ev ->
            scale.onTouchEvent(ev)
            if (!scale.isInProgress) gestures.onTouchEvent(ev)
            true
        }
    }

    private fun tapFocus(x: Float, y: Float, lock: Boolean) {
        val c = camera.caps ?: return
        val vx = (x / overlay.width).coerceIn(0f, 1f)
        val vy = (y / overlay.height).coerceIn(0f, 1f)
        val sp = CameraController.viewToSensor(vx, vy, c.sensorOrientation, c.isFront)
        analyzer.meterPoint = vx to vy
        val focusMode = if (captureSettings.focusMode == FocusMode.MANUAL) FocusMode.MANUAL else captureSettings.focusMode
        applySettings(captureSettings.copy(touchPoint = sp, aeLock = lock, afLocked = lock, focusMode = focusMode))
        camera.triggerAutofocus()
        overlay.showFocus(x, y, lock)
        if (lock) overlay.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    // ------------------------------------------------------------------------------------------
    // Shutter

    @SuppressLint("ClickableViewAccessibility")
    private fun setupShutter() {
        shutter.setOnClickListener { onShutter() }
        shutter.setOnLongClickListener {
            if (mode == ShootingMode.SPORTS || mode == ShootingMode.PRO) { startHoldBurst(); true } else false
        }
        shutter.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) shutterHeld = false
            false
        }
    }

    private fun onShutter() {
        if (mode == ShootingMode.PANORAMA) { togglePanorama(); return }
        if (shotJob?.isActive == true) {
            if (mode == ShootingMode.SEQUENCE || mode == ShootingMode.LONG_EXPOSURE) { shotJob?.cancel(); showMessage("Interrompido") }
            return
        }
        val q = (application as UltraCameraApp).processing
        if (!q.canAccept(0)) { showMessage(getString(R.string.processing_queue_full)); return }
        shotJob = lifecycleScope.launch {
            try {
                val t = settings.timerSeconds
                if (t > 0) countdown(t)
                shutter.busy = true
                val m = mode; val st = sceneStats
                // Capture + frame copies/accumulation run off the main thread; UI callbacks post back.
                val r = withContext(Dispatchers.Default) { executor.shoot(m, st, this@CameraActivity) }
                if (!r.submitted && r.message != null) showMessage(r.message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage("Falha na captura: ${e.message}")
            } finally {
                shutter.busy = false
                shutter.progress = -1f
                tvCountdown.visibility = View.GONE
            }
        }
    }

    private suspend fun countdown(seconds: Int) {
        tvCountdown.visibility = View.VISIBLE
        for (i in seconds downTo 1) {
            tvCountdown.text = i.toString()
            tvCountdown.scaleX = 1.3f; tvCountdown.scaleY = 1.3f
            tvCountdown.animate().scaleX(1f).scaleY(1f).setDuration(300).start()
            if (settings.shutterSound) sound?.play(MediaActionSound.FOCUS_COMPLETE)
            delay(1000)
        }
        tvCountdown.visibility = View.GONE
    }

    private fun startHoldBurst() {
        if (shotJob?.isActive == true) return
        shutterHeld = true
        shotJob = lifecycleScope.launch {
            try {
                val m = mode
                val n = withContext(Dispatchers.Default) { executor.holdBurst(m, this@CameraActivity) { shutterHeld } }
                showMessage("Rajada: $n fotos")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage("Rajada interrompida: ${e.message}")
            } finally {
                shutter.progress = -1f
            }
        }
    }

    private fun togglePanorama() {
        val p = panorama
        if (p == null) {
            val session = executor.PanoramaSession(this)
            panorama = session
            shutter.accent = 0xFFFF5252.toInt()
            shotJob = lifecycleScope.launch {
                try {
                    val r = withContext(Dispatchers.Default) { session.run(); session.finish() }
                    if (!r.submitted) r.message?.let { showMessage(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    showMessage("Panorama falhou: ${e.message}")
                } finally {
                    panorama = null
                    shutter.accent = 0xFFFFFFFF.toInt()
                    shutter.progress = -1f
                }
            }
        } else {
            p.running = false
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (settings.volumeKeyShutter && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_CAMERA)) {
            if (event.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ShotUi --------------------------------------------------------------------------------

    override fun onShutterFeedback() {
        runOnUiThread {
            if (settings.shutterSound) sound?.play(MediaActionSound.SHUTTER_CLICK)
            if (settings.haptics) shutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            flashOverlay.alpha = 0.85f
            flashOverlay.animate().alpha(0f).setDuration(220).start()
        }
    }

    override fun onCaptureProgress(done: Int, total: Int, message: String?) {
        runOnUiThread {
            shutter.progress = if (total > 0) done.toFloat() / total else -1f
            if (message != null) showMessage(message, 1200)
            else if (total > 1) showMessage(getString(R.string.capturing_frames, done, total), 900)
        }
    }

    override fun onMessage(message: String) { runOnUiThread { showMessage(message) } }

    private fun showMessage(text: String, duration: Long = 2200) {
        tvMessage.text = text
        tvMessage.visibility = View.VISIBLE
        tvMessage.alpha = 1f
        tvMessage.removeCallbacks(hideMessage)
        tvMessage.postDelayed(hideMessage, duration)
    }

    private val hideMessage = Runnable { tvMessage.animate().alpha(0f).setDuration(250).withEndAction { tvMessage.visibility = View.GONE }.start() }

    // ------------------------------------------------------------------------------------------
    // Top bar

    private fun setupTopBar() {
        findViewById<View>(R.id.btn_settings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        findViewById<ImageButton>(R.id.btn_flash).setOnClickListener {
            if (camera.caps?.flashAvailable != true) { showMessage("Esta lente não tem flash"); return@setOnClickListener }
            settings.flashMode = (settings.flashMode + 1) % 4
            applySettings(captureSettings.copy(flash = FlashMode.entries[settings.flashMode]))
            updateTopBar()
        }
        findViewById<View>(R.id.btn_timer).setOnClickListener {
            val opts = listOf(0, 3, 5, 10)
            settings.timerSeconds = opts[(opts.indexOf(settings.timerSeconds) + 1) % opts.size]
            showMessage(if (settings.timerSeconds == 0) "Temporizador desligado" else "Temporizador ${settings.timerSeconds}s")
            updateTopBar()
        }
        findViewById<View>(R.id.btn_grid).setOnClickListener {
            val g = GridType.entries
            settings.grid = g[(settings.grid.ordinal + 1) % g.size]
            overlay.grid = settings.grid
        }
        findViewById<View>(R.id.chip_hdr).setOnClickListener {
            settings.hdrSetting = (settings.hdrSetting + 1) % 3
            showMessage(when (settings.hdrSetting) { 0 -> "HDR desligado (Auto)"; 1 -> "HDR automático"; else -> "HDR sempre ligado (Auto)" })
            updateTopBar()
        }
        findViewById<View>(R.id.chip_ai).setOnClickListener {
            settings.aiEnhance = !settings.aiEnhance
            showMessage(if (settings.aiEnhance) "Aprimoramento por cena ativado (sem inventar detalhes)" else "Aprimoramento por cena desativado")
            updateTopBar()
        }
        findViewById<View>(R.id.chip_res).setOnClickListener { chooseResolution() }
        findViewById<View>(R.id.chip_format).setOnClickListener { chooseFormat() }
        findViewById<View>(R.id.chip_profile).setOnClickListener { chooseProfile() }
    }

    private fun updateTopBar() {
        val flashIcon = when (FlashMode.entries[settings.flashMode.coerceIn(0, 3)]) {
            FlashMode.OFF -> R.drawable.ic_flash_off
            FlashMode.AUTO -> R.drawable.ic_flash_auto
            FlashMode.ON -> R.drawable.ic_flash_on
            FlashMode.TORCH -> R.drawable.ic_flashlight
        }
        findViewById<ImageButton>(R.id.btn_flash).setImageResource(flashIcon)
        findViewById<ImageButton>(R.id.btn_timer).alpha = if (settings.timerSeconds > 0) 1f else 0.6f
        findViewById<TextView>(R.id.chip_hdr).apply {
            text = when (settings.hdrSetting) { 0 -> "HDR off"; 1 -> "HDR A"; else -> "HDR on" }
            isSelected = settings.hdrSetting > 0
            visibility = if (mode == ShootingMode.AUTO || mode == ShootingMode.LANDSCAPE) View.VISIBLE else View.GONE
        }
        findViewById<TextView>(R.id.chip_ai).apply { text = "IA"; isSelected = settings.aiEnhance }
        findViewById<TextView>(R.id.chip_res).text = when (settings.resolution) {
            ResolutionChoice.UHD_8K -> "8K"
            ResolutionChoice.MAX_NATIVE -> "MAX"
            ResolutionChoice.BINNED_4_3 -> "4:3"
            ResolutionChoice.WIDE_16_9 -> "16:9"
            ResolutionChoice.SQUARE -> "1:1"
            ResolutionChoice.SR_8K -> "8K SR"
        }
        findViewById<TextView>(R.id.chip_format).text = when (settings.format) {
            OutputFormat.JPEG -> "JPEG"
            OutputFormat.JPEG_MAX -> "JPEG 100"
            OutputFormat.PNG -> "PNG"
            OutputFormat.HEIF -> "HEIF"
            OutputFormat.RAW_DNG -> "RAW"
            OutputFormat.RAW_DNG_JPEG -> "RAW+J"
        }
        findViewById<TextView>(R.id.chip_profile).text = profileName(settings.profile)
    }

    private fun chooseResolution() {
        val caps = camera.caps ?: return
        val conf = CaptureConfigurator(caps)
        val native8k = conf.supportsNative8k
        val maxJ = listOfNotNull(caps.largestJpeg, caps.largestJpegMaxRes).maxByOrNull { it.width.toLong() * it.height }
        val items = listOf(
            ResolutionChoice.UHD_8K to (if (native8k) "8K UHD 7680×4320 (nativo)" else "8K UHD — indisponível nativo neste sensor (usa máxima nativa)"),
            ResolutionChoice.MAX_NATIVE to "Máxima nativa ${maxJ?.let { "${it.width}×${it.height} (${CaptureConfigurator.fmtMp(it)})" } ?: ""}",
            ResolutionChoice.BINNED_4_3 to "4:3 padrão (pixel binning, melhor em pouca luz)",
            ResolutionChoice.WIDE_16_9 to "16:9 nativo",
            ResolutionChoice.SQUARE to "1:1 nativo",
            ResolutionChoice.SR_8K to "8K por super-resolução (ampliado, rotulado)",
        )
        AlertDialog.Builder(this).setTitle("Resolução")
            .setSingleChoiceItems(items.map { it.second }.toTypedArray(), items.indexOfFirst { it.first == settings.resolution }) { d, i ->
                settings.resolution = items[i].first
                d.dismiss()
                updateTopBar()
                openCamera(reconfigureOnly = true)
            }.show()
    }

    private fun chooseFormat() {
        val caps = camera.caps
        val items = OutputFormat.entries.filter { f -> !f.includesRaw || caps?.supportsRaw == true }
        val names = items.map {
            when (it) {
                OutputFormat.JPEG -> "JPEG (qualidade ${settings.jpegQuality})"
                OutputFormat.JPEG_MAX -> "JPEG qualidade máxima (100)"
                OutputFormat.PNG -> "PNG (sem perdas)"
                OutputFormat.HEIF -> "HEIF" + if (caps?.supportsHeic == true) " (nativo do ISP)" else " (codificador HEVC)"
                OutputFormat.RAW_DNG -> "RAW DNG"
                OutputFormat.RAW_DNG_JPEG -> "RAW DNG + JPEG"
            }
        }
        AlertDialog.Builder(this).setTitle("Formato")
            .setSingleChoiceItems(names.toTypedArray(), items.indexOf(settings.format)) { d, i ->
                settings.format = items[i]
                d.dismiss()
                updateTopBar()
                openCamera(reconfigureOnly = true)
            }.show()
    }

    private fun chooseProfile() {
        val list = ColorProfile.entries
        AlertDialog.Builder(this).setTitle("Perfil de imagem")
            .setSingleChoiceItems(list.map { profileName(it) }.toTypedArray(), list.indexOf(settings.profile)) { d, i ->
                settings.profile = list[i]
                d.dismiss()
                updateTopBar()
            }.show()
    }

    private fun profileName(p: ColorProfile) = when (p) {
        ColorProfile.NATURAL -> "Natural"
        ColorProfile.VIVID -> "Vívido"
        ColorProfile.PROFESSIONAL -> "Profissional"
        ColorProfile.CINEMATIC -> "Cinema"
        ColorProfile.NEUTRAL -> "Neutro"
    }

    // ------------------------------------------------------------------------------------------
    // State observation

    private fun observeState() {
        val q = (application as UltraCameraApp).processing
        lastShownInfo = if (q.state.value.lastInfo == "recovered") null else q.state.value.lastSaved?.uri?.toString()
        lastShownError = q.state.value.lastError
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    q.state.collect { st ->
                        st.lastThumbnail?.let { thumb.setImageBitmap(it) }
                        val busy = st.queued > 0
                        thumbProgress.visibility = if (busy) View.VISIBLE else View.GONE
                        if (busy && st.stage.isNotEmpty()) {
                            tvProcessing.visibility = View.VISIBLE
                            tvProcessing.text = getString(R.string.processing, st.stage, (st.progress * 100).roundToInt()) +
                                if (st.queued > 1) "  (+${st.queued - 1})" else ""
                        } else tvProcessing.visibility = View.GONE
                        if (st.lastError != null && st.lastError != lastShownError) showMessage("Erro no processamento: ${st.lastError}", 4000)
                        lastShownError = st.lastError
                        val savedUri = st.lastSaved?.uri?.toString()
                        if (savedUri != null && savedUri != lastShownInfo) {
                            run {
                                val label = if (st.lastInfo == "recovered") getString(R.string.recovered_photo)
                                    else getString(R.string.saved, st.lastSaved!!.displayName + (st.lastInfo?.let { " · $it" } ?: ""))
                                showMessage(label, 1800)
                            }
                        }
                        lastShownInfo = savedUri ?: lastShownInfo
                    }
                }
                launch {
                    camera.live.collect { l ->
                        pro.refresh(l)
                        updateInfo()
                    }
                }
                launch {
                    camera.state.collect { s ->
                        if (s is CamState.Error) {
                            when (s.code) {
                                1 -> showMessage(getString(R.string.camera_in_use))
                                3 -> showMessage(getString(R.string.camera_disabled))
                                else -> showMessage(getString(R.string.camera_error, s.message))
                            }
                            if (s.recoverable) scheduleReopen()
                        }
                    }
                }
                launch {
                    thermal.status.collect {
                        findViewById<View>(R.id.ic_thermal).visibility = if (thermal.isHot) View.VISIBLE else View.GONE
                        if (thermal.isCritical) showMessage(getString(R.string.thermal_critical))
                        else if (thermal.isHot) showMessage(getString(R.string.thermal_warning))
                    }
                }
            }
        }
        // Load the latest thumbnail from the repository at start.
        lifecycleScope.launch {
            val item = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try { com.ultracamera.pro.storage.PhotoRepository(this@CameraActivity, settings).latest() } catch (e: Exception) { null }
            }
            if (item != null && q.state.value.lastThumbnail == null) {
                val bmp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try { contentResolver.loadThumbnail(item.uri, android.util.Size(192, 192), null) } catch (e: Exception) { null }
                }
                bmp?.let { thumb.setImageBitmap(it) }
            }
        }
    }

    private fun updateInfo() {
        val l = camera.live.value
        val c = camera.caps ?: return
        val parts = ArrayList<String>()
        lens?.let { parts += "${it.label} ${String.format(java.util.Locale.US, "%.0fmm", it.equivalentFocal)}" }
        if (l.aperture > 0) parts += String.format(java.util.Locale.US, "f/%.1f", l.aperture)
        if (l.iso > 0) parts += "ISO ${l.iso}"
        if (l.exposureNs > 0) parts += ShotExecutor.formatShutter(l.exposureNs)
        if (l.estimatedKelvin > 0) parts += "${l.estimatedKelvin}K"
        config?.let { parts += it.description }
        if (motion.isStill) parts += "tripé"
        tvInfo.text = parts.joinToString("  ·  ")
        if (!c.manualSensor && mode.showsProControls) tvInfo.append("  ·  sem controle manual")
    }

    // ------------------------------------------------------------------------------------------
    // Orientation

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val snapped = when {
                    o >= 315 || o < 45 -> 0
                    o < 135 -> 90
                    o < 225 -> 180
                    else -> 270
                }
                if (snapped != deviceOrientation) {
                    deviceOrientation = snapped
                    rotateUi(-snapped.toFloat())
                    updateJpegOrientation()
                    overlay.deviceRotation = snapped
                }
            }
        }
    }

    private fun updateJpegOrientation() {
        val c = camera.caps ?: return
        camera.jpegOrientation = if (c.isFront) (c.sensorOrientation - deviceOrientation + 360) % 360
        else (c.sensorOrientation + deviceOrientation) % 360
    }

    private fun rotateUi(deg: Float) {
        val target = if (deg < -180) deg + 360 else deg
        listOf(R.id.btn_settings, R.id.btn_flash, R.id.btn_timer, R.id.btn_grid, R.id.thumb, R.id.btn_flip, R.id.tv_countdown)
            .forEach { findViewById<View>(it)?.animate()?.rotation(target)?.setDuration(220)?.start() }
    }
}

private val ShootingMode.isBurstLike get() = acquisition == Acquisition.JPEG_BURST
