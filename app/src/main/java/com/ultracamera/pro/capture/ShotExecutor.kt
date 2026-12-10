package com.ultracamera.pro.capture

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.os.Build
import com.ultracamera.imaging.FinishOptions
import com.ultracamera.imaging.FrameAccumulator
import com.ultracamera.imaging.Resample
import com.ultracamera.imaging.YuvFrame
import com.ultracamera.pro.camera.CameraController
import com.ultracamera.pro.camera.CapturedFrame
import com.ultracamera.pro.camera.ExposureOverride
import com.ultracamera.pro.camera.FocusMode
import com.ultracamera.pro.camera.StreamSpec
import com.ultracamera.pro.sensors.MotionSensors
import com.ultracamera.pro.sensors.ThermalGovernor
import com.ultracamera.pro.settings.AppSettings
import com.ultracamera.pro.settings.OutputFormat
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.yield
import java.util.Date
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Scene statistics from the live preview, used by Auto decisions. */
data class SceneStats(val clippedHigh: Float = 0f, val clippedLow: Float = 0f, val meanLuma: Float = 118f)

/** Callbacks to the UI during a shot. */
interface ShotUi {
    fun onShutterFeedback()
    fun onCaptureProgress(done: Int, total: Int, message: String? = null)
    fun onMessage(message: String)
}

/**
 * Executes one shot for the current mode: plans exposures from real metering and hardware limits,
 * captures the frames, and hands a [ShotJob] to the [ProcessingQueue].
 */
class ShotExecutor(
    private val camera: CameraController,
    private val queue: ProcessingQueue,
    private val settings: AppSettings,
    private val motion: MotionSensors,
    private val thermal: ThermalGovernor,
) {
    var config: CaptureConfig? = null

    class ShotResult(val submitted: Boolean, val message: String? = null)

    private fun finishOptions(scene: com.ultracamera.imaging.SceneType = com.ultracamera.imaging.SceneType.GENERAL) = FinishOptions(
        profile = settings.profile,
        aiStrength = if (settings.aiEnhance) settings.aiStrength else 0f,
        scene = scene,
        sharpness = settings.sharpness,
        noiseReduction = settings.noiseReduction,
    )

    private val rotation get() = camera.jpegOrientation
    private val mirror get() = (camera.caps?.isFront == true) && settings.mirrorFront

    private fun meta(r: CaptureResult?, manualExposure: Boolean = false): PhotoMeta {
        val caps = camera.caps
        val lens = camera.lens
        return PhotoMeta(
            date = Date(),
            exposureNs = r?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            iso = r?.get(CaptureResult.SENSOR_SENSITIVITY),
            fNumber = r?.get(CaptureResult.LENS_APERTURE) ?: caps?.aperture,
            focalMm = r?.get(CaptureResult.LENS_FOCAL_LENGTH) ?: caps?.focalLength,
            focal35 = lens?.equivalentFocal?.times(camera.live.value.zoomRatio)?.roundToInt(),
            flashFired = r?.get(CaptureResult.FLASH_STATE) == CameraMetadata.FLASH_STATE_FIRED,
            manualWb = camera.settings.wbMode != com.ultracamera.pro.camera.WbMode.AUTO,
            manualExposure = manualExposure || !camera.settings.isFullAuto,
            lensModel = lens?.let { "${Build.MODEL} ${it.label} ${String.format(java.util.Locale.US, "%.0fmm eq.", it.equivalentFocal)}" },
            orientation = 1,
        )
    }

    private fun newId() = UUID.randomUUID().toString().take(12)

    private fun yuvStream(): StreamSpec = camera.stream(ImageFormat.YUV_420_888) ?: throw IllegalStateException("No YUV stream")

    private fun frameBytes(s: StreamSpec) = s.size.width.toLong() * s.size.height * 3 / 2

    /** Limits the burst length by available heap. */
    private fun memoryLimitedFrames(n: Int, s: StreamSpec): Int {
        val rt = Runtime.getRuntime()
        val free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        val work = frameBytes(s) * 9 // merge accumulators and temporaries
        val fit = ((free * 0.8 - work) / frameBytes(s)).toInt()
        return max(1, min(n, fit))
    }

    private fun timeoutFor(frames: Int, exposureNs: Long) = 4000L + frames * (400L + exposureNs / 1_000_000L)

    suspend fun shoot(mode: ShootingMode, stats: SceneStats, ui: ShotUi): ShotResult {
        val cfg = config ?: return ShotResult(false, "Câmera não configurada")
        if (!camera.isReady) return ShotResult(false, "Câmera não está pronta")
        if (thermal.isCritical && mode.acquisition == Acquisition.YUV_BURST && mode != ShootingMode.PORTRAIT) {
            ui.onMessage("Temperatura crítica: captura de quadro único")
        }
        return when (mode) {
            ShootingMode.PRO, ShootingMode.HIGH_RES -> shootSingle(mode, cfg, ui)
            ShootingMode.PRO_RAW -> shootRaw(mode, cfg, ui)
            ShootingMode.SPORTS, ShootingMode.SEQUENCE -> shootSequence(mode, cfg, ui)
            ShootingMode.AUTO, ShootingMode.LANDSCAPE -> shootAuto(mode, cfg, stats, ui)
            ShootingMode.HDR -> shootHdr(mode, ui)
            ShootingMode.NIGHT -> shootNight(mode, ui, astro = false)
            ShootingMode.ASTRO -> shootNight(mode, ui, astro = true)
            ShootingMode.PORTRAIT -> shootBurstJob(mode, JobKind.PORTRAIT, thermal.scaleFrames(3), ui)
            ShootingMode.MACRO -> shootBurstJob(mode, JobKind.MULTI_FRAME, thermal.scaleFrames(4), ui)
            ShootingMode.SR_8K -> shootBurstJob(mode, JobKind.SUPER_RES, thermal.scaleFrames(settings.srFrames).coerceAtLeast(4), ui, geometry = cfg.geometry)
            ShootingMode.LONG_EXPOSURE -> shootLongExposure(mode, ui)
            ShootingMode.PANORAMA -> ShotResult(false, "Use o controle de panorama")
        }
    }

    // ---------------------------------------------------------------------------------------

    private suspend fun shootSingle(mode: ShootingMode, cfg: CaptureConfig, ui: ShotUi): ShotResult {
        camera.precaptureIfNeeded()
        val st = camera.spec?.stills?.firstOrNull() ?: return ShotResult(false, "Sem saída")
        val manual = camera.manualExposure()
        val req = camera.buildStill(listOf(st))
        ui.onShutterFeedback()
        val f = camera.capture(listOf(req), timeoutFor(1, manual?.exposureNs ?: 0L)).first()
        return submitSingleFrame(mode, cfg, f, ui)
    }

    private fun submitSingleFrame(mode: ShootingMode, cfg: CaptureConfig, f: CapturedFrame, ui: ShotUi, extraNotes: List<String> = emptyList()): ShotResult {
        val meta = meta(f.result)
        val notes = extraNotes + cfg.description
        val job = when {
            f.heic != null -> ShotJob(newId(), mode, JobKind.PASSTHROUGH_JPEG, jpeg = f.heic, format = OutputFormat.HEIF,
                quality = settings.jpegQuality, finish = finishOptions(), aiAuto = false, meta = meta, notes = notes)
            f.jpeg != null && (cfg.geometry is OutputGeometry.NativeCropScale || !settings.profile.isIdentity || settings.aiEnhance) ->
                ShotJob(newId(), mode, JobKind.JPEG_GEOMETRY, jpeg = f.jpeg, geometry = cfg.geometry, format = settings.format,
                    quality = settings.jpegQuality, finish = finishOptions(), aiAuto = settings.aiEnhance, meta = meta, notes = notes, mirror = mirror)
            f.jpeg != null -> ShotJob(newId(), mode, JobKind.PASSTHROUGH_JPEG, jpeg = f.jpeg, format = OutputFormat.JPEG,
                quality = settings.jpegQuality, finish = finishOptions(), aiAuto = false, meta = meta.copy(description = notes.joinToString("; ")))
            f.yuv != null -> ShotJob(newId(), mode, JobKind.YUV_SINGLE, frames = listOf(f.yuv), rotation = rotation, mirror = mirror,
                geometry = cfg.geometry, format = settings.format, quality = settings.jpegQuality, finish = finishOptions(),
                aiAuto = settings.aiEnhance, meta = meta, notes = notes)
            else -> return ShotResult(false, "Quadro sem dados")
        }
        queue.submit(job)
        return ShotResult(true)
    }

    private suspend fun shootRaw(mode: ShootingMode, cfg: CaptureConfig, ui: ShotUi): ShotResult {
        val raw = camera.stream(ImageFormat.RAW_SENSOR)
        if (raw == null) return shootSingle(mode, cfg, ui).also { ui.onMessage("RAW indisponível nesta lente: JPEG salvo") }
        val jpeg = camera.stream(ImageFormat.JPEG)
        val n = memoryLimitedFrames(thermal.scaleFrames(settings.rawStackFrames).coerceIn(1, 8), StreamSpec(raw.format, raw.size))
        val manual = camera.manualExposure()
        val requests = (0 until n).map { i ->
            camera.buildStill(listOfNotNull(raw, if (i == 0) jpeg else null), override = manual)
        }
        ui.onShutterFeedback()
        val frames = camera.capture(requests, timeoutFor(n, manual?.exposureNs ?: 50_000_000L), { ui.onCaptureProgress(it, n) })
        val first = frames.first()
        val c = camera.caps ?: return ShotResult(false)
        val raws = frames.mapNotNull { it.raw }
        if (raws.isEmpty()) return ShotResult(false, "RAW não recebido")
        val job = ShotJob(
            newId(), mode, JobKind.RAW, jpeg = first.jpeg, rotation = rotation, mirror = mirror,
            format = settings.format, quality = settings.jpegQuality, finish = finishOptions(), aiAuto = false,
            meta = meta(first.result),
            raw = RawPayload(raws, first.rawSize!!, c.chars, first.result),
        )
        queue.submit(job)
        return ShotResult(true)
    }

    private suspend fun shootSequence(mode: ShootingMode, cfg: CaptureConfig, ui: ShotUi): ShotResult {
        val count = if (mode == ShootingMode.SPORTS) 1 else settings.sequenceCount.coerceIn(2, 100)
        val interval = if (mode == ShootingMode.SEQUENCE) settings.sequenceIntervalMs else 0L
        val override = if (mode == ShootingMode.SPORTS) sportsExposure() else camera.manualExposure()
        val st = camera.spec?.stills?.firstOrNull() ?: return ShotResult(false)
        var saved = 0
        if (interval <= 0L && count > 1) {
            // Max-speed burst in chunks (bounded memory).
            var remaining = count
            while (remaining > 0 && coroutineContext.isActive) {
                val chunk = min(remaining, 5)
                if (!queue.canAccept(chunk * 3_000_000L)) { delay(150); continue }
                val reqs = (0 until chunk).map { camera.buildStill(listOf(st), override = override) }
                ui.onShutterFeedback()
                val frames = camera.capture(reqs, timeoutFor(chunk, override?.exposureNs ?: 0L))
                for (f in frames) { submitSingleFrame(mode, cfg, f, ui, listOf("sequence ${saved + 1}/$count")); saved++ }
                remaining -= chunk
                ui.onCaptureProgress(saved, count)
            }
        } else {
            for (i in 0 until count) {
                if (!coroutineContext.isActive) break
                ui.onShutterFeedback()
                val f = camera.capture(listOf(camera.buildStill(listOf(st), override = override)), timeoutFor(1, override?.exposureNs ?: 0L)).first()
                submitSingleFrame(mode, cfg, f, ui, listOf("sequence ${i + 1}/$count"))
                saved++
                ui.onCaptureProgress(saved, count)
                if (i < count - 1 && interval > 0) delay(interval)
            }
        }
        return ShotResult(saved > 0)
    }

    /** Continuous burst while the shutter is held (Sports mode). */
    suspend fun holdBurst(mode: ShootingMode, ui: ShotUi, isHeld: () -> Boolean): Int {
        val cfg = config ?: return 0
        val st = camera.spec?.stills?.firstOrNull() ?: return 0
        val override = if (mode == ShootingMode.SPORTS) sportsExposure() else camera.manualExposure()
        var n = 0
        val max = settings.burstMax
        while (isHeld() && n < max && coroutineContext.isActive) {
            if (!queue.canAccept(6_000_000L)) { delay(100); continue }
            val chunk = min(3, max - n)
            val reqs = (0 until chunk).map { camera.buildStill(listOf(st), override = override) }
            ui.onShutterFeedback()
            val frames = try { camera.capture(reqs, timeoutFor(chunk, override?.exposureNs ?: 0L)) } catch (e: Exception) { break }
            for (f in frames) { submitSingleFrame(mode, cfg, f, ui, listOf("burst ${n + 1}")); n++ }
            ui.onCaptureProgress(n, max, "Rajada: $n")
            yield()
        }
        return n
    }

    /** Shutter priority for motion: fixed fast shutter, ISO from metered exposure. */
    private fun sportsExposure(): ExposureOverride? {
        val c = camera.caps ?: return null
        if (!c.manualSensor) return null
        val s = camera.settings
        if (!s.shutterAuto || !s.isoAuto) return camera.manualExposure()
        val metered = camera.meteredExposure() ?: return null
        val t = c.clampExposure(settings.sportsShutterNs)
        val iso = c.clampIso((metered.exposureNs.toDouble() * metered.iso / t).roundToInt())
        return ExposureOverride(t, iso)
    }

    private suspend fun shootAuto(mode: ShootingMode, cfg: CaptureConfig, stats: SceneStats, ui: ShotUi): ShotResult {
        if (cfg.primary.format != ImageFormat.YUV_420_888) return shootSingle(mode, cfg, ui)
        val metered = camera.meteredExposure()
        val lowLight = metered != null && (metered.iso >= 1600 || (metered.exposureNs >= 50_000_000L && metered.iso >= 640))
        val c = camera.caps
        val hdrSetting = settings.hdrSetting
        val highDr = stats.clippedHigh > 0.015f && stats.clippedLow > 0.03f || stats.clippedHigh > 0.04f
        if (!settings.multiFrameAuto || thermal.isCritical) {
            return shootBurstJob(mode, JobKind.YUV_SINGLE, 1, ui, lowLight = lowLight)
        }
        if (lowLight && c?.manualSensor == true) return shootNight(mode, ui, astro = false, frames = thermal.scaleFrames(min(8, settings.nightFrames)))
        if (c?.manualSensor == true && metered != null && (hdrSetting == 2 || (hdrSetting == 1 && highDr))) return shootHdr(mode, ui)
        return shootBurstJob(mode, JobKind.MULTI_FRAME, thermal.scaleFrames(settings.mfnrFrames), ui, lowLight = lowLight)
    }

    /** Generic burst of identical frames (current exposure settings) -> pipeline [kind]. */
    private suspend fun shootBurstJob(
        mode: ShootingMode, kind: JobKind, requested: Int, ui: ShotUi,
        geometry: OutputGeometry = config?.geometry ?: OutputGeometry.AsCaptured, lowLight: Boolean = false,
    ): ShotResult {
        val st = yuvStream()
        val n = memoryLimitedFrames(requested, st)
        if (!queue.canAccept(frameBytes(st) * n)) return ShotResult(false, "Aguarde o processamento anterior")
        camera.precaptureIfNeeded()
        val manual = camera.manualExposure()
        // Cap handheld per-frame exposure for burst merges to limit motion blur; keep brightness via ISO.
        val override = manual?.let { limitHandheld(it, if (motion.isStill) 1_000_000_000L else 100_000_000L) }
        val reqs = (0 until n).map { camera.buildStill(listOf(st), override = override) }
        ui.onShutterFeedback()
        val frames = camera.capture(reqs, timeoutFor(n, override?.exposureNs ?: 66_000_000L), { ui.onCaptureProgress(it, n) })
        val yuv = frames.mapNotNull { it.yuv }
        if (yuv.isEmpty()) return ShotResult(false, "Sem quadros")
        val effectiveKind = if (yuv.size == 1 && kind == JobKind.MULTI_FRAME) JobKind.YUV_SINGLE else kind
        queue.submit(
            ShotJob(newId(), mode, effectiveKind, frames = yuv, rotation = rotation, mirror = mirror, geometry = geometry,
                format = settings.format, quality = settings.jpegQuality, finish = finishOptions(),
                aiAuto = settings.aiEnhance, meta = meta(frames.first().result), portraitBlur = settings.portraitBlur,
                lowLight = lowLight, notes = listOfNotNull(config?.description), namePrefix = if (kind == JobKind.SUPER_RES) "UCP_SR" else "UCP"),
        )
        return ShotResult(true)
    }

    private fun limitHandheld(e: ExposureOverride, maxNs: Long): ExposureOverride {
        val c = camera.caps ?: return e
        if (e.exposureNs <= maxNs) return e
        val k = e.exposureNs.toDouble() / maxNs
        return ExposureOverride(maxNs, c.clampIso((e.iso * k).roundToInt()))
    }

    private suspend fun shootHdr(mode: ShootingMode, ui: ShotUi): ShotResult {
        val c = camera.caps ?: return ShotResult(false)
        val st = yuvStream()
        val evs = if (settings.hdrBrackets >= 5) floatArrayOf(-3f, -1.5f, 0f, 1f, 2f) else floatArrayOf(-2f, 0f, 1.3f)
        val refIndex = evs.indexOfFirst { it == 0f }
        val n = memoryLimitedFrames(evs.size, st)
        if (n < evs.size) return shootBurstJob(mode, JobKind.MULTI_FRAME, n, ui)
        if (!queue.canAccept(frameBytes(st) * n)) return ShotResult(false, "Aguarde o processamento anterior")
        val frames: List<CapturedFrame>
        val base = camera.meteredExposure()
        if (c.manualSensor && base != null) {
            val maxT = if (motion.isStill) 1_000_000_000L else 125_000_000L
            val e0 = base.exposureNs.toDouble() * base.iso
            val reqs = evs.map { ev ->
                val target = e0 * 2.0.pow(ev.toDouble())
                val minIso = c.isoRange?.lower ?: 50
                var t = (target / max(minIso, min(base.iso, 400))).roundToLong()
                t = min(t, maxT)
                val iso = c.clampIso((target / t).roundToInt())
                t = c.clampExposure((target / iso).roundToLong())
                camera.buildStill(listOf(st), override = ExposureOverride(t, iso))
            }
            ui.onShutterFeedback()
            frames = camera.capture(reqs, timeoutFor(evs.size, maxT), { ui.onCaptureProgress(it, evs.size) })
        } else {
            // No manual sensor control: bracket with AE compensation, one frame at a time.
            val out = ArrayList<CapturedFrame>()
            ui.onShutterFeedback()
            for ((i, ev) in evs.withIndex()) {
                val req = camera.buildStill(listOf(st), aeCompensationEv = ev)
                delay(350) // let AE settle on the new compensation
                out += camera.capture(listOf(req), timeoutFor(1, 100_000_000L))
                ui.onCaptureProgress(i + 1, evs.size)
            }
            frames = out
        }
        val yuv = frames.mapNotNull { it.yuv }
        if (yuv.size < evs.size) return ShotResult(false, "Bracketing incompleto")
        queue.submit(
            ShotJob(newId(), mode, JobKind.HDR, frames = yuv, referenceIndex = refIndex, rotation = rotation, mirror = mirror,
                geometry = config?.geometry ?: OutputGeometry.AsCaptured, format = settings.format, quality = settings.jpegQuality,
                finish = finishOptions(), aiAuto = settings.aiEnhance, meta = meta(frames[refIndex].result, true),
                notes = listOf("brackets EV " + evs.joinToString(" ") { String.format(java.util.Locale.US, "%+.1f", it) })),
        )
        return ShotResult(true)
    }

    private suspend fun shootNight(mode: ShootingMode, ui: ShotUi, astro: Boolean, frames: Int? = null): ShotResult {
        val c = camera.caps ?: return ShotResult(false)
        val st = yuvStream()
        val still = motion.isStill
        if (astro && !still) ui.onMessage("Astro funciona melhor em tripé")
        val metered = camera.meteredExposure()
        val requested = frames ?: thermal.scaleFrames(settings.nightFrames)
        val n = memoryLimitedFrames(requested.coerceIn(2, 16), st)
        if (!queue.canAccept(frameBytes(st) * n)) return ShotResult(false, "Aguarde o processamento anterior")
        val prevSettings = camera.settings
        var override: ExposureOverride? = null
        if (c.manualSensor && metered != null) {
            val maxRange = c.exposureRange?.upper ?: 250_000_000L
            val maxT = when {
                astro -> min(maxRange, 8_000_000_000L)
                still -> min(maxRange, 1_000_000_000L)
                else -> min(maxRange, 125_000_000L)
            }
            val e0 = metered.exposureNs.toDouble() * metered.iso * if (astro) 2.0 else 0.85
            val minIso = c.isoRange?.lower ?: 50
            var t = (e0 / (if (astro) 800 else minIso)).roundToLong().coerceIn(metered.exposureNs, maxT)
            if (astro) t = maxT
            val iso = c.clampIso((e0 / t).roundToInt().coerceAtMost(if (astro) 3200 else Int.MAX_VALUE))
            t = c.clampExposure(t)
            override = ExposureOverride(t, iso)
            if (astro && c.hasManualFocus && prevSettings.focusMode != FocusMode.MANUAL) {
                camera.updateSettings(prevSettings.copy(focusMode = FocusMode.MANUAL, focusDiopters = 0f))
                delay(400)
            }
        }
        ui.onShutterFeedback()
        ui.onMessage(if (still) "Tripé detectado: exposições longas" else "Mantenha o aparelho firme…")
        val reqs = (0 until n).map { camera.buildStill(listOf(st), override = override) }
        val captured = try {
            camera.capture(reqs, timeoutFor(n, override?.exposureNs ?: 100_000_000L), { ui.onCaptureProgress(it, n) },
                burst = !astro)
        } finally {
            if (astro && camera.settings != prevSettings) camera.updateSettings(prevSettings)
        }
        val yuv = captured.mapNotNull { it.yuv }
        if (yuv.isEmpty()) return ShotResult(false, "Sem quadros")
        queue.submit(
            ShotJob(newId(), mode, if (astro) JobKind.ASTRO else JobKind.NIGHT, frames = yuv, rotation = rotation, mirror = mirror,
                geometry = config?.geometry ?: OutputGeometry.AsCaptured, format = settings.format, quality = settings.jpegQuality,
                finish = finishOptions(), aiAuto = settings.aiEnhance, meta = meta(captured.first().result, override != null),
                lowLight = true,
                notes = listOfNotNull(override?.let { "per-frame ${formatShutter(it.exposureNs)} ISO ${it.iso}" }, if (still) "tripod" else "handheld")),
        )
        return ShotResult(true)
    }

    private suspend fun shootLongExposure(mode: ShootingMode, ui: ShotUi): ShotResult {
        val st = yuvStream()
        val seconds = settings.longExposureSeconds.coerceIn(1, 30)
        val trails = settings.longExposureTrails
        val align = !motion.isStill
        val acc = FrameAccumulator(align = align, lighten = trails)
        val override = camera.manualExposure()
        val endAt = System.currentTimeMillis() + seconds * 1000L
        var first: CapturedFrame? = null
        ui.onShutterFeedback()
        while (System.currentTimeMillis() < endAt && coroutineContext.isActive) {
            val reqs = (0 until 3).map { camera.buildStill(listOf(st), override = override) }
            val frames = camera.capture(reqs, timeoutFor(3, override?.exposureNs ?: 33_000_000L))
            for (f in frames) {
                val y = f.yuv ?: continue
                if (first == null) first = f
                acc.add(y)
            }
            val elapsed = seconds * 1000L - (endAt - System.currentTimeMillis())
            ui.onCaptureProgress((elapsed / 1000).toInt().coerceAtMost(seconds), seconds, "Exposição ${elapsed / 1000}/${seconds}s · ${acc.count} quadros")
        }
        if (acc.count == 0) return ShotResult(false, "Sem quadros")
        val merged = acc.result()
        queue.submit(
            ShotJob(newId(), mode, JobKind.YUV_SINGLE, frames = listOf(merged), rotation = rotation, mirror = mirror,
                geometry = config?.geometry ?: OutputGeometry.AsCaptured, format = settings.format, quality = settings.jpegQuality,
                finish = finishOptions(), aiAuto = false, meta = meta(first?.result).copy(exposureNs = seconds * 1_000_000_000L),
                notes = listOf((if (trails) "light trails" else "long exposure") + " ${seconds}s from ${acc.count} frames" + if (align) " (stabilized)" else " (tripod)")),
        )
        return ShotResult(true)
    }

    // ---------------------------------------------------------------------------------------
    // Panorama

    inner class PanoramaSession(private val ui: ShotUi) {
        private val frames = ArrayList<YuvFrame>()
        private val shifts = ArrayList<Float>()
        private var lastAngle = 0f
        private var firstResult: CaptureResult? = null
        @Volatile var running = true
        val count get() = frames.size
        var focalPx = 0f; private set
        private var stepRad = 0.35f

        suspend fun run() {
            val c = camera.caps ?: return
            val st = yuvStream()
            // Focal length in pixels for this stream (square pixels).
            val ps = c.physicalSize
            val activeW = c.activeArray.width().toFloat()
            val pixW = c.pixelArray?.width?.toFloat() ?: activeW
            val zoom = camera.live.value.zoomRatio.coerceAtLeast(0.1f)
            focalPx = if (ps != null && ps.width > 0f) {
                val activeWidthMm = ps.width * activeW / pixW
                c.focalLength * st.size.width / activeWidthMm * zoom
            } else st.size.width / 2f / kotlin.math.tan(c.horizontalFov / 2) * zoom
            // Portrait sweep: frame width (after rotation) is the sensor's short side.
            val upW = if (rotation % 180 == 90) st.size.height else st.size.width
            val hfovUpright = 2f * kotlin.math.atan(upW / 2f / focalPx)
            stepRad = hfovUpright * 0.45f
            camera.updateSettings(camera.settings.copy(aeLock = true, awbLock = true))
            motion.resetIntegration()
            ui.onMessage("Gire lentamente para a direita")
            try {
                while (running && frames.size < 14 && coroutineContext.isActive) {
                    val angle = sweepAngle()
                    if (frames.isEmpty() || angle - lastAngle >= stepRad) {
                        val f = camera.capture(listOf(camera.buildStill(listOf(st))), 3000).first()
                        val y = f.yuv ?: continue
                        if (firstResult == null) firstResult = f.result
                        shifts += if (frames.isEmpty()) 0f else (angle - lastAngle) * focalPx
                        frames += Resample.rotate(y, rotation)
                        lastAngle = angle
                        ui.onShutterFeedback()
                        ui.onCaptureProgress(frames.size, 14, "Panorama: ${frames.size} quadros")
                    }
                    if (motion.angularSpeed > 1.2f) ui.onMessage("Mais devagar")
                    delay(30)
                }
            } finally {
                camera.updateSettings(camera.settings.copy(aeLock = false, awbLock = false))
            }
        }

        /** Horizontal sweep angle for a phone held upright (rotation about the device Y axis), sign-normalized. */
        private fun sweepAngle(): Float {
            val a = if (rotation % 180 == 90) -motion.yawAboutY else -motion.yawAboutX
            return kotlin.math.abs(a)
        }

        fun finish(): ShotResult {
            running = false
            if (frames.size < 2) return ShotResult(false, "Panorama precisa de pelo menos 2 quadros")
            queue.submit(
                ShotJob(newId(), ShootingMode.PANORAMA, JobKind.PANORAMA, frames = frames.toList(), rotation = 0, mirror = false,
                    format = settings.format, quality = settings.jpegQuality, finish = finishOptions(), aiAuto = false,
                    meta = meta(firstResult), panoramaFocalPx = focalPx, panoramaShifts = shifts.toFloatArray()),
            )
            return ShotResult(true)
        }
    }

    companion object {
        fun formatShutter(ns: Long): String = if (ns >= 500_000_000L) String.format(java.util.Locale.US, "%.1fs", ns / 1e9).replace(".0s", "s")
        else "1/" + (1e9 / ns).roundToInt()
    }
}
