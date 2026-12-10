package com.ultracamera.pro.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.util.Log
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import com.ultracamera.imaging.Bokeh
import com.ultracamera.imaging.CropRect
import com.ultracamera.imaging.FinishOptions
import com.ultracamera.imaging.PanoramaStitcher
import com.ultracamera.imaging.PipelineOutput
import com.ultracamera.imaging.Pipelines
import com.ultracamera.imaging.ProgressListener
import com.ultracamera.imaging.RawStacker
import com.ultracamera.imaging.Resample
import com.ultracamera.imaging.SceneType
import com.ultracamera.imaging.Version
import com.ultracamera.imaging.YuvFrame
import com.ultracamera.pro.camera.ImageUtils
import com.ultracamera.pro.settings.AppSettings
import com.ultracamera.pro.settings.OutputFormat
import com.ultracamera.pro.storage.MediaSaver
import com.ultracamera.pro.storage.OriginalsStore
import com.ultracamera.pro.storage.PendingStore
import com.ultracamera.pro.storage.SavedPhoto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** What the processing stage should do with captured data. */
enum class JobKind { PASSTHROUGH_JPEG, JPEG_GEOMETRY, YUV_SINGLE, MULTI_FRAME, NIGHT, ASTRO, HDR, SUPER_RES, LONG_EXPOSURE, PANORAMA, PORTRAIT, RAW }

/** RAW payload for DNG writing. */
class RawPayload(
    val frames: List<ShortArray>,
    val size: Size,
    val characteristics: CameraCharacteristics,
    val result: CaptureResult,
    val referenceIndex: Int = 0,
)

class ShotJob(
    val id: String,
    val mode: ShootingMode,
    val kind: JobKind,
    val frames: List<YuvFrame> = emptyList(),
    val jpeg: ByteArray? = null,
    val referenceIndex: Int = 0,
    /** Clockwise rotation (degrees) to make pixels upright. */
    val rotation: Int = 0,
    val mirror: Boolean = false,
    val geometry: OutputGeometry = OutputGeometry.AsCaptured,
    val format: OutputFormat,
    val quality: Int,
    val finish: FinishOptions,
    val aiAuto: Boolean,
    val meta: PhotoMeta,
    val raw: RawPayload? = null,
    val panoramaFocalPx: Float = 0f,
    val panoramaShifts: FloatArray? = null,
    val portraitBlur: Float = 0.5f,
    val longExposureTrails: Boolean = false,
    val longExposureAlign: Boolean = true,
    val lowLight: Boolean = false,
    val notes: List<String> = emptyList(),
    val namePrefix: String = "UCP",
) {
    val heapBytes: Long get() = frames.sumOf { it.width.toLong() * it.height * 3 / 2 } + (jpeg?.size ?: 0) +
        (raw?.frames?.sumOf { it.size.toLong() * 2 } ?: 0L)
}

data class ProcessingState(
    val queued: Int = 0,
    val stage: String = "",
    val progress: Float = 0f,
    val lastSaved: SavedPhoto? = null,
    val lastThumbnail: Bitmap? = null,
    val lastError: String? = null,
    val lastInfo: String? = null,
)

/**
 * Background processing queue. Jobs run one at a time (each one is internally parallel) so peak
 * memory stays bounded; the UI never blocks. Every computational job first stores its reference
 * frame in [PendingStore] so a crash or process death never loses the shot.
 */
class ProcessingQueue(private val context: Context, private val settings: AppSettings) {
    private val tag = "ProcessingQueue"
    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val saver = MediaSaver(context, settings)
    private val pending = PendingStore(context)
    private val originals = OriginalsStore(context)
    private val queued = AtomicInteger()
    private val queuedBytes = AtomicLong()

    private val _state = MutableStateFlow(ProcessingState())
    val state: StateFlow<ProcessingState> = _state

    /** Whether another job of [bytes] can be accepted without risking an out-of-memory. */
    fun canAccept(bytes: Long): Boolean {
        val rt = Runtime.getRuntime()
        val budget = (rt.maxMemory() * 0.55).toLong()
        return queued.get() < 3 && queuedBytes.get() + bytes < budget
    }

    val isBusy get() = queued.get() > 0

    fun submit(job: ShotJob) {
        queued.incrementAndGet()
        queuedBytes.addAndGet(job.heapBytes)
        _state.value = _state.value.copy(queued = queued.get(), stage = "fila", progress = 0f, lastError = null)
        scope.launch {
            try {
                process(job)
            } catch (e: Throwable) {
                Log.e(tag, "Job ${job.id} failed", e)
                // Last resort: publish whatever we have so the shot is not lost.
                val fallback = try { publishFallback(job) } catch (e2: Throwable) { null }
                _state.value = _state.value.copy(lastError = (e.message ?: e.javaClass.simpleName), lastSaved = fallback ?: _state.value.lastSaved)
            } finally {
                queuedBytes.addAndGet(-job.heapBytes)
                val left = queued.decrementAndGet()
                _state.value = _state.value.copy(queued = left, stage = if (left == 0) "" else _state.value.stage)
            }
        }
    }

    /** Publishes reference frames left behind by a killed process. */
    fun recoverPending() {
        scope.launch {
            for (p in pending.list()) {
                try {
                    val sub = p.meta.optString("folder", "Recuperadas")
                    val name = p.meta.optString("name", MediaSaver.timestampName()) + "_recuperada.jpg"
                    val saved = saver.save(name, "image/jpeg", saver.subfolder(sub), sourceFile = p.jpeg)
                    pending.remove(p.id)
                    _state.value = _state.value.copy(lastSaved = saved, lastInfo = "recovered")
                } catch (e: Exception) {
                    Log.w(tag, "Recovery failed: ${e.message}")
                }
            }
        }
    }

    private fun progress(stage: String, f: Float) {
        _state.value = _state.value.copy(stage = stage, progress = f.coerceIn(0f, 1f))
    }

    private fun process(job: ShotJob) {
        when (job.kind) {
            JobKind.PASSTHROUGH_JPEG -> saveJpegPassthrough(job)
            JobKind.RAW -> saveRaw(job)
            else -> processYuvOrGeometry(job)
        }
    }

    private fun baseName(job: ShotJob) = MediaSaver.timestampName(job.namePrefix, job.meta.date)

    private fun saveJpegPassthrough(job: ShotJob) {
        val bytes = job.jpeg ?: return
        val name = baseName(job) + if (job.format == OutputFormat.HEIF) ".heic" else ".jpg"
        val mime = if (job.format == OutputFormat.HEIF) "image/heic" else "image/jpeg"
        val tmp = File(context.cacheDir, "${job.id}.tmp")
        tmp.writeBytes(bytes)
        if (mime == "image/jpeg") {
            // Keep the ISP's EXIF, add software/description and lens info.
            try {
                val exif = ExifInterface(tmp.absolutePath)
                exif.setAttribute(ExifInterface.TAG_SOFTWARE, job.meta.software)
                if (job.meta.description.isNotEmpty()) exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, job.meta.description)
                job.meta.lensModel?.let { exif.setAttribute(ExifInterface.TAG_LENS_MODEL, it) }
                if (exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY) == null) job.meta.iso?.let {
                    exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString())
                }
                if (exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME) == null) job.meta.exposureNs?.let {
                    exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString())
                }
                exif.saveAttributes()
            } catch (e: Exception) { Log.w(tag, "EXIF: ${e.message}") }
        }
        val saved = saver.save(name, mime, saver.subfolder(job.mode.folder, job.meta.date), job.meta.date.time, sourceFile = tmp)
        tmp.delete()
        publish(saved, thumbnailFromJpeg(bytes))
    }

    private fun saveRaw(job: ShotJob) {
        val raw = job.raw ?: return
        val chars = raw.characteristics
        val caps = com.ultracamera.pro.camera.CameraCaps("dng", chars)
        var data = raw.frames[raw.referenceIndex]
        val notes = ArrayList(job.notes)
        if (raw.frames.size > 1) {
            progress("RAW stack", 0f)
            val frames = raw.frames.map { RawStacker.RawFrame(raw.size.width, raw.size.height, it) }
            val np = raw.result.get(CaptureResult.SENSOR_NOISE_PROFILE)
            val s = np?.firstOrNull()?.first?.toFloat()
            val o = np?.firstOrNull()?.second?.toFloat()
            val r = RawStacker().stack(frames, raw.referenceIndex, caps.blackLevels(), caps.whiteLevel ?: 1023, s, o) { st, f -> progress(st, f) }
            data = r.data
            notes += "RAW stack of ${raw.frames.size} frames (%.1f effective)".format(r.mergedFrames)
        }
        val name = baseName(job) + ".dng"
        val tmp = File(context.cacheDir, "${job.id}.dng")
        DngCreator(chars, raw.result).use { dng ->
            dng.setOrientation(exifOrientation(job.rotation, job.mirror))
            dng.setDescription((listOf("Ultra Camera Pro 8K") + notes).joinToString("; "))
            tmp.outputStream().use { out -> dng.writeByteBuffer(out, raw.size, ImageUtils.shortsToByteBuffer(data), 0) }
        }
        val saved = saver.save(name, "image/x-adobe-dng", saver.subfolder(job.mode.folder, job.meta.date), job.meta.date.time, sourceFile = tmp)
        tmp.delete()
        var thumb: Bitmap? = null
        job.jpeg?.let { jpeg ->
            val jName = baseName(job) + ".jpg"
            val jt = File(context.cacheDir, "${job.id}.jpg")
            jt.writeBytes(jpeg)
            saver.save(jName, "image/jpeg", saver.subfolder(job.mode.folder, job.meta.date), job.meta.date.time, sourceFile = jt)
            jt.delete()
            thumb = thumbnailFromJpeg(jpeg)
        }
        publish(saved, thumb)
    }

    private fun processYuvOrGeometry(job: ShotJob) {
        val name = baseName(job)
        // 1) Crash safety: persist the reference frame first.
        val refUpright: YuvFrame? = job.frames.getOrNull(job.referenceIndex)?.let { orient(it, job) }
        val refJpeg = refUpright?.let { Encoding.yuvToJpeg(it, 92) }
        if (refJpeg != null && job.kind != JobKind.YUV_SINGLE) {
            pending.add(job.id, refJpeg, JSONObject().put("name", name).put("folder", job.mode.folder))
        } else if (job.kind == JobKind.JPEG_GEOMETRY && job.jpeg != null) {
            pending.add(job.id, job.jpeg, JSONObject().put("name", name).put("folder", job.mode.folder))
        }
        // ISP JPEGs may carry their rotation in EXIF instead of in the pixels.
        val rotation = if (job.kind == JobKind.JPEG_GEOMETRY && job.jpeg != null) {
            try { ExifInterface(job.jpeg.inputStream()).rotationDegrees } catch (_: Exception) { 0 }
        } else job.rotation
        val listener = ProgressListener { s, f -> progress(stageName(job.kind, s), f) }
        // 2) Scene analysis (optional "AI").
        var finish = job.finish
        val notes = ArrayList(job.notes)
        if (job.aiAuto && finish.aiStrength > 0f && job.frames.isNotEmpty()) {
            val (scene, labels) = MlHelpers.classifyScene(job.frames[job.referenceIndex], job.lowLight)
            finish = finish.copy(scene = scene)
            if (labels.isNotEmpty()) notes += "scene: ${scene.name.lowercase()} (${labels.joinToString(", ")})"
        }
        // 3) Pipeline.
        val out: PipelineOutput = when (job.kind) {
            JobKind.JPEG_GEOMETRY -> {
                val jpeg = job.jpeg!!
                val (w, h) = Encoding.jpegSize(jpeg)
                val crop = geometryCrop(w, h, job.geometry)
                progress("decodificando", 0.1f)
                val frame = Encoding.decodeJpegRegionToYuv(jpeg, Rect(crop.left, crop.top, crop.left + crop.width, crop.top + crop.height))
                Pipelines.single(frame, finish.copy(sharpness = finish.sharpness * 0.5f)).also { notes += "from ISP JPEG ${w}x$h" }
            }
            JobKind.YUV_SINGLE -> Pipelines.single(job.frames[0], finish)
            JobKind.MULTI_FRAME -> Pipelines.multiFrame(job.frames, finish, listener)
            JobKind.NIGHT -> Pipelines.night(job.frames, finish, astro = false, progress = listener)
            JobKind.ASTRO -> Pipelines.night(job.frames, finish, astro = true, progress = listener)
            JobKind.HDR -> Pipelines.hdr(job.frames, job.referenceIndex, finish, listener)
            JobKind.LONG_EXPOSURE -> Pipelines.longExposure(job.frames, job.longExposureAlign, job.longExposureTrails, finish, listener)
            JobKind.PORTRAIT -> {
                val base = if (job.frames.size > 1) Pipelines.multiFrame(job.frames, finish.copy(scene = SceneType.PORTRAIT), listener)
                else Pipelines.single(job.frames[0], finish.copy(scene = SceneType.PORTRAIT))
                progress("segmentação", 0.9f)
                val mask = MlHelpers.personMask(base.frame)
                if (mask != null) {
                    PipelineOutput(Bokeh.render(base.frame, mask, job.portraitBlur), base.notes + "background blur (on-device segmentation, %.0f%%)".format(job.portraitBlur * 100))
                } else PipelineOutput(base.frame, base.notes + "no person detected: blur skipped")
            }
            JobKind.SUPER_RES -> {
                val g = job.geometry as? OutputGeometry.SuperRes ?: OutputGeometry.SuperRes(16, 9, 7680, 4320)
                val f0 = job.frames[0]
                // Output dimensions in sensor orientation (landscape).
                val landscape = f0.width >= f0.height
                val ow = if (landscape) g.width else g.height
                val oh = if (landscape) g.height else g.width
                val crop = Resample.centeredAspectCrop(f0.width, f0.height, ow, oh)
                Pipelines.superResolution(job.frames, crop, ow, oh, finish, listener)
            }
            JobKind.PANORAMA -> {
                val r = PanoramaStitcher().stitch(job.frames, job.panoramaFocalPx, job.panoramaShifts, listener)
                val n = mutableListOf("panorama of ${r.framesUsed} frames (cylindrical, gain-compensated)")
                Pipelines.single(r.frame, finish).let { PipelineOutput(it.frame, n + it.notes) }
            }
            else -> Pipelines.single(job.frames[0], finish)
        }
        notes += out.notes
        // 4) Geometry (native crop/scale only: never upscale here), then orientation.
        var frame = out.frame
        if (job.kind != JobKind.JPEG_GEOMETRY && job.kind != JobKind.SUPER_RES) {
            frame = applyNativeGeometry(frame, job.geometry, notes)
        } else if (job.kind == JobKind.JPEG_GEOMETRY) {
            frame = scaleToGeometry(frame, job.geometry, notes)
        }
        frame = orient(frame, job, rotation)
        // 5) Encode + save.
        progress("salvando", 0.97f)
        val upscaled = out.isUpscaled
        val labelSuffix = if (upscaled) "_SR8K" else ""
        val description = buildString {
            append(Version.NAME)
            if (upscaled) append(" | SUPER-RESOLUTION (UPSCALED, NOT A NATIVE CAPTURE)")
            append(" | ").append(job.mode.id).append(" | ").append(notes.joinToString("; "))
        }
        val meta = job.meta.copy(description = description)
        var fmt = job.format
        if (fmt.includesRaw) fmt = OutputFormat.JPEG_MAX
        val quality = if (fmt == OutputFormat.JPEG_MAX) 100 else job.quality
        val tmp = File(context.cacheDir, "${job.id}.out")
        Encoding.encodeToFile(frame, fmt, quality, tmp, meta)
        val isHeif = fmt == OutputFormat.HEIF && isHeifFile(tmp)
        val ext = when { fmt == OutputFormat.PNG -> "png"; isHeif -> "heic"; else -> "jpg" }
        val mime = when (ext) { "png" -> "image/png"; "heic" -> "image/heic"; else -> "image/jpeg" }
        val fileName = "$name$labelSuffix.$ext"
        val saved = saver.save(fileName, mime, saver.subfolder(job.mode.folder, job.meta.date), job.meta.date.time, sourceFile = tmp)
        tmp.delete()
        if (settings.saveOriginal && refJpeg != null && job.kind !in setOf(JobKind.YUV_SINGLE, JobKind.PANORAMA)) {
            try { originals.put(fileName, refJpeg) } catch (_: Exception) {}
        }
        pending.remove(job.id)
        val tw = ((frame.width / 16) and 1.inv()).coerceAtLeast(2)
        val th = ((frame.height / 16) and 1.inv()).coerceAtLeast(2)
        val thumb = Encoding.yuvToBitmap(Resample.resample(frame, CropRect(0, 0, frame.width, frame.height), tw, th))
        publish(saved, thumb, "${frame.width}x${frame.height}" + if (upscaled) " (SR)" else "")
    }

    private fun isHeifFile(f: File): Boolean {
        val b = ByteArray(12)
        f.inputStream().use { it.read(b) }
        return String(b, 4, 4) == "ftyp"
    }

    private fun publish(saved: SavedPhoto, thumb: Bitmap?, info: String? = null) {
        _state.value = _state.value.copy(lastSaved = saved, lastThumbnail = thumb ?: _state.value.lastThumbnail, progress = 1f, lastInfo = info)
    }

    private fun publishFallback(job: ShotJob): SavedPhoto? {
        val ref = job.frames.getOrNull(job.referenceIndex) ?: return null
        val jpeg = Encoding.yuvToJpeg(orient(ref, job), 95)
        val tmp = File(context.cacheDir, "${job.id}.fb")
        tmp.writeBytes(jpeg)
        val saved = saver.save(baseName(job) + "_ref.jpg", "image/jpeg", saver.subfolder(job.mode.folder), sourceFile = tmp)
        tmp.delete()
        pending.remove(job.id)
        return saved
    }

    private fun orient(f: YuvFrame, job: ShotJob, rotation: Int = job.rotation): YuvFrame {
        var out = Resample.rotate(f, rotation)
        if (job.mirror) out = Resample.mirror(out)
        return out
    }

    private fun stageName(kind: JobKind, s: String) = when (s) {
        "align" -> "alinhando"
        "merge" -> "mesclando"
        "superres" -> "super-resolução"
        "upscale" -> "ampliando"
        "weights", "blend" -> "fusão HDR"
        "warp", "register" -> "panorama"
        else -> s
    } + if (kind == JobKind.NIGHT) " (noite)" else ""

    private fun geometryCrop(w: Int, h: Int, g: OutputGeometry): CropRect = when (g) {
        is OutputGeometry.NativeCropScale -> {
            val landscape = w >= h
            if (landscape) Resample.centeredAspectCrop(w, h, g.aw, g.ah) else Resample.centeredAspectCrop(w, h, g.ah, g.aw)
        }
        else -> CropRect(0, 0, w and 1.inv(), h and 1.inv())
    }

    /** Crop to aspect and downscale to the target size when the native data allows (never upscales). */
    private fun applyNativeGeometry(frame: YuvFrame, g: OutputGeometry, notes: MutableList<String>): YuvFrame {
        if (g !is OutputGeometry.NativeCropScale) return frame
        val crop = geometryCrop(frame.width, frame.height, g)
        val cropped = Resample.crop(frame, crop)
        return scaleToGeometry(cropped, g, notes)
    }

    private fun scaleToGeometry(frame: YuvFrame, g: OutputGeometry, notes: MutableList<String>): YuvFrame {
        if (g !is OutputGeometry.NativeCropScale) return frame
        val landscape = frame.width >= frame.height
        val tw = if (landscape) g.width else g.height
        val th = if (landscape) g.height else g.width
        if (frame.width == tw && frame.height == th) return frame
        return if (frame.width >= tw && frame.height >= th) {
            notes += "native downscale ${frame.width}x${frame.height} -> ${tw}x$th"
            Resample.resample(frame, CropRect(0, 0, frame.width, frame.height), tw and 1.inv(), th and 1.inv())
        } else {
            notes += "target ${tw}x$th exceeds native data; kept native ${frame.width}x${frame.height}"
            frame
        }
    }

    private fun thumbnailFromJpeg(jpeg: ByteArray): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        var s = 1
        while (o.outWidth / (s * 2) >= 240) s *= 2
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = s })
        val exif = ExifInterface(jpeg.inputStream())
        val rot = exif.rotationDegrees
        if (rot != 0 && bmp != null) {
            val m = android.graphics.Matrix().apply { postRotate(rot.toFloat()) }
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        } else bmp
    } catch (e: Exception) { null }

    companion object {
        /** EXIF orientation constant for a clockwise rotation (+ optional mirror). */
        fun exifOrientation(rotation: Int, mirror: Boolean): Int = when ((rotation % 360 + 360) % 360) {
            90 -> if (mirror) ExifInterface.ORIENTATION_TRANSPOSE else ExifInterface.ORIENTATION_ROTATE_90
            180 -> if (mirror) ExifInterface.ORIENTATION_FLIP_VERTICAL else ExifInterface.ORIENTATION_ROTATE_180
            270 -> if (mirror) ExifInterface.ORIENTATION_TRANSVERSE else ExifInterface.ORIENTATION_ROTATE_270
            else -> if (mirror) ExifInterface.ORIENTATION_FLIP_HORIZONTAL else ExifInterface.ORIENTATION_NORMAL
        }
    }
}
