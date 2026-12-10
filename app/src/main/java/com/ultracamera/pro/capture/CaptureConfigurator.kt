package com.ultracamera.pro.capture

import android.graphics.ImageFormat
import android.util.Size
import com.ultracamera.pro.camera.CameraCaps
import com.ultracamera.pro.camera.SessionSpec
import com.ultracamera.pro.camera.StreamSpec
import com.ultracamera.pro.settings.OutputFormat
import com.ultracamera.pro.settings.ResolutionChoice
import kotlin.math.abs

/** Final geometry of the delivered image. */
sealed class OutputGeometry {
    /** Deliver frames at their captured size. */
    data object AsCaptured : OutputGeometry()
    /** Centre crop to aspect [aw]:[ah] and (optionally down-)scale to exactly [width]x[height] from native pixels. */
    data class NativeCropScale(val aw: Int, val ah: Int, val width: Int, val height: Int) : OutputGeometry()
    /** Multi-frame super-resolution to [width]x[height] (upscaled, labelled as such). */
    data class SuperRes(val aw: Int, val ah: Int, val width: Int, val height: Int) : OutputGeometry()
}

/** The plan for one mode/format/resolution combination on a specific camera. */
data class CaptureConfig(
    val candidates: List<SessionSpec>,
    val primary: StreamSpec,
    val raw: StreamSpec?,
    val jpegCompanion: StreamSpec?,
    val geometry: OutputGeometry,
    /** Human readable description shown in the UI (e.g. "8K nativo de 50 MP"). */
    val description: String,
    /** Notes about choices forced by hardware limits (shown once to the user). */
    val limitation: String? = null,
)

/**
 * Resolves user choices against the real stream configuration map. Never claims a size the
 * hardware cannot produce: native 8K is offered only when a native stream covers 7680x4320 in a
 * 16:9 crop; otherwise the best native size is used and 8K is available only as explicit SR.
 */
class CaptureConfigurator(private val caps: CameraCaps) {

    companion object {
        const val UHD8K_W = 7680
        const val UHD8K_H = 4320
        /** Max frame size for multi-frame merges (memory bound). */
        const val MAX_BURST_PIXELS = 16_500_000L
        const val PANORAMA_PIXELS = 3_200_000L

        fun aspectOf(s: Size): Float = s.width.toFloat() / s.height
        fun is43(s: Size) = abs(aspectOf(s) - 4f / 3f) < 0.02f
        fun is169(s: Size) = abs(aspectOf(s) - 16f / 9f) < 0.02f
        fun mp(s: Size) = s.width.toLong() * s.height / 1e6
        fun fmtMp(s: Size) = String.format(java.util.Locale.US, "%.1f MP", mp(s)).replace(".0 MP", " MP")

        /** Size of the largest centred crop with aspect aw:ah. */
        fun cropSize(s: Size, aw: Int, ah: Int): Size {
            val target = aw.toFloat() / ah
            return if (aspectOf(s) > target) Size((s.height * target).toInt(), s.height) else Size(s.width, (s.width / target).toInt())
        }
    }

    /** Whether a native source can deliver 7680x4320 without upscaling, and from which stream. */
    fun native8kSource(format: Int): StreamSpec? {
        val all = caps.sizes(format).map { StreamSpec(format, it, false) } +
            caps.sizes(format, maxRes = true).map { StreamSpec(format, it, true) }
        return all.filter {
            val c = cropSize(it.size, 16, 9)
            c.width >= UHD8K_W && c.height >= UHD8K_H
        }.minByOrNull { it.size.width.toLong() * it.size.height }
    }

    val supportsNative8k: Boolean get() = native8kSource(ImageFormat.JPEG) != null || native8kSource(ImageFormat.YUV_420_888) != null

    fun previewSizeFor(aspect: Float): Size {
        val sizes = caps.previewSizes()
        val matching = sizes.filter { abs(aspectOf(it) - aspect) < 0.02f && it.width <= 1920 && it.height <= 1440 }
        return matching.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.filter { it.width <= 1920 }.maxByOrNull { it.width.toLong() * it.height }
            ?: Size(1280, 960)
    }

    private fun largestDefault(format: Int, pred: (Size) -> Boolean = { true }, maxPixels: Long = Long.MAX_VALUE): Size? =
        caps.sizes(format).filter { pred(it) && it.width.toLong() * it.height <= maxPixels }.maxByOrNull { it.width.toLong() * it.height }

    /** Largest YUV size suitable for multi-frame processing (prefers 4:3, the full sensor FOV). */
    fun burstYuvSize(maxPixels: Long = MAX_BURST_PIXELS): Size =
        largestDefault(ImageFormat.YUV_420_888, ::is43, maxPixels)
            ?: largestDefault(ImageFormat.YUV_420_888, { true }, maxPixels)
            ?: caps.sizes(ImageFormat.YUV_420_888).lastOrNull() ?: Size(1920, 1080)

    fun configure(mode: ShootingMode, format: OutputFormat, resolution: ResolutionChoice): CaptureConfig {
        val wantsRaw = format.includesRaw && caps.supportsRaw
        val needsYuvForFormat = format == OutputFormat.PNG || (format == OutputFormat.HEIF && !caps.supportsHeic)
        return when {
            mode == ShootingMode.PANORAMA -> yuvConfig(burstYuvSize(PANORAMA_PIXELS), OutputGeometry.AsCaptured, "Panorama")
            mode == ShootingMode.SR_8K || resolution == ResolutionChoice.SR_8K && mode.acquisition == Acquisition.YUV_BURST -> srConfig()
            mode.acquisition == Acquisition.RAW || (wantsRaw && mode in setOf(ShootingMode.PRO, ShootingMode.HIGH_RES)) ->
                rawConfig(resolution, mode == ShootingMode.HIGH_RES, format)
            mode.acquisition == Acquisition.YUV_BURST -> burstConfig(mode, resolution)
            mode.acquisition == Acquisition.JPEG_BURST -> {
                val s = largestDefault(ImageFormat.JPEG, ::is43) ?: caps.largestJpeg ?: Size(4000, 3000)
                jpegConfig(StreamSpec(ImageFormat.JPEG, s), OutputGeometry.AsCaptured, "Rajada ${fmtMp(s)}")
            }
            else -> singleConfig(mode, resolution, needsYuvForFormat, format)
        }
    }

    private fun srConfig(): CaptureConfig {
        val s = burstYuvSize()
        val native = supportsNative8k
        return yuvConfig(
            s, OutputGeometry.SuperRes(16, 9, UHD8K_W, UHD8K_H),
            "8K por super-resolução multiquadro (de ${fmtMp(s)})",
            if (native) null else "Este sensor não entrega 8K nativo a apps de terceiros; 8K é obtido por super-resolução e rotulado como ampliado.",
        )
    }

    private fun burstConfig(mode: ShootingMode, resolution: ResolutionChoice): CaptureConfig {
        // AUTO with 8K requested and a native 8K source: single high-res frame, native downscale.
        if (mode == ShootingMode.AUTO && resolution == ResolutionChoice.UHD_8K) {
            val src = native8kSource(ImageFormat.JPEG)
            if (src != null) {
                return jpegConfig(src, OutputGeometry.NativeCropScale(16, 9, UHD8K_W, UHD8K_H), "8K nativo (de ${fmtMp(src.size)})")
            }
        }
        if ((mode == ShootingMode.AUTO || mode == ShootingMode.LANDSCAPE) && resolution == ResolutionChoice.MAX_NATIVE) {
            val maxJ = maxNativeJpeg()
            if (maxJ != null && maxJ.size.width.toLong() * maxJ.size.height > MAX_BURST_PIXELS) {
                return jpegConfig(maxJ, OutputGeometry.AsCaptured, "Máxima nativa ${fmtMp(maxJ.size)}")
            }
        }
        val s = burstYuvSize()
        val geometry = when (resolution) {
            ResolutionChoice.WIDE_16_9 -> {
                val c = cropSize(s, 16, 9); OutputGeometry.NativeCropScale(16, 9, c.width and 1.inv(), c.height and 1.inv())
            }
            ResolutionChoice.SQUARE -> {
                val c = cropSize(s, 1, 1); OutputGeometry.NativeCropScale(1, 1, c.width and 1.inv(), c.height and 1.inv())
            }
            else -> OutputGeometry.AsCaptured
        }
        val lim = if (resolution == ResolutionChoice.UHD_8K && !supportsNative8k)
            "8K nativo indisponível neste sensor: usando a maior resolução nativa (${fmtMp(s)}). Use o modo SR 8K para ampliação rotulada." else null
        return yuvConfig(s, geometry, "Multiquadro ${fmtMp(s)}", lim)
    }

    private fun maxNativeJpeg(): StreamSpec? {
        val d = caps.largestJpeg?.let { StreamSpec(ImageFormat.JPEG, it, false) }
        val m = caps.largestJpegMaxRes?.let { StreamSpec(ImageFormat.JPEG, it, true) }
        return listOfNotNull(d, m).maxByOrNull { it.size.width.toLong() * it.size.height }
    }

    private fun singleConfig(mode: ShootingMode, resolution: ResolutionChoice, needsYuv: Boolean, format: OutputFormat): CaptureConfig {
        val fmt = when {
            needsYuv -> ImageFormat.YUV_420_888
            format == OutputFormat.HEIF && caps.supportsHeic -> ImageFormat.HEIC
            else -> ImageFormat.JPEG
        }
        fun largest(maxResAllowed: Boolean, pred: (Size) -> Boolean = { true }): StreamSpec? {
            val d = caps.sizes(fmt).filter(pred).maxByOrNull { it.width.toLong() * it.height }?.let { StreamSpec(fmt, it, false) }
            val m = if (maxResAllowed) caps.sizes(fmt, true).filter(pred).maxByOrNull { it.width.toLong() * it.height }?.let { StreamSpec(fmt, it, true) } else null
            return listOfNotNull(d, m).maxByOrNull { it.size.width.toLong() * it.size.height }
        }
        val effective = if (mode == ShootingMode.HIGH_RES) ResolutionChoice.MAX_NATIVE else resolution
        val (stream, geometry, desc, lim) = when (effective) {
            ResolutionChoice.UHD_8K -> {
                val src = native8kSource(fmt)
                if (src != null) Quad(src, OutputGeometry.NativeCropScale(16, 9, UHD8K_W, UHD8K_H) as OutputGeometry, "8K nativo (de ${fmtMp(src.size)})", null)
                else {
                    val l = largest(true)!!
                    Quad(l, OutputGeometry.AsCaptured, "Máxima nativa ${fmtMp(l.size)}",
                        "8K nativo indisponível neste sensor: usando ${fmtMp(l.size)} nativos. Use o modo SR 8K para ampliação rotulada.")
                }
            }
            ResolutionChoice.MAX_NATIVE -> largest(true)!!.let { Quad(it, OutputGeometry.AsCaptured, "Máxima nativa ${fmtMp(it.size)}", null) }
            ResolutionChoice.BINNED_4_3 -> largest(false, ::is43)!!.let { Quad(it, OutputGeometry.AsCaptured, "4:3 ${fmtMp(it.size)}", null) }
            ResolutionChoice.WIDE_16_9 -> {
                val direct = largest(true, ::is169)
                val base = largest(true)!!
                if (direct != null && direct.size.width >= cropSize(base.size, 16, 9).width) Quad(direct, OutputGeometry.AsCaptured, "16:9 ${fmtMp(direct.size)}", null)
                else { val c = cropSize(base.size, 16, 9); Quad(base, OutputGeometry.NativeCropScale(16, 9, c.width and 1.inv(), c.height and 1.inv()), "16:9 ${fmtMp(c)}", null) }
            }
            ResolutionChoice.SQUARE -> {
                val base = largest(false, ::is43) ?: largest(false)!!
                val c = cropSize(base.size, 1, 1)
                Quad(base, OutputGeometry.NativeCropScale(1, 1, c.width and 1.inv(), c.height and 1.inv()), "1:1 ${fmtMp(c)}", null)
            }
            ResolutionChoice.SR_8K -> return srConfig()
        }
        return if (fmt == ImageFormat.YUV_420_888) yuvConfig(stream.size, geometry, desc, lim, stream.maxRes)
        else jpegConfig(stream, geometry, desc, lim)
    }

    private data class Quad(val a: StreamSpec, val b: OutputGeometry, val c: String, val d: String?)

    private fun rawConfig(resolution: ResolutionChoice, highRes: Boolean, format: OutputFormat): CaptureConfig {
        if (!caps.supportsRaw) {
            val j = singleConfig(ShootingMode.PRO, resolution, false, OutputFormat.JPEG)
            return j.copy(limitation = "Esta lente não expõe RAW (RAW_SENSOR) a apps de terceiros; salvando JPEG.")
        }
        val rawDefault = caps.largestRaw?.let { StreamSpec(ImageFormat.RAW_SENSOR, it, false) }
        val rawMax = caps.largestRawMaxRes?.let { StreamSpec(ImageFormat.RAW_SENSOR, it, true) }
        val useMax = (highRes || resolution == ResolutionChoice.MAX_NATIVE) && rawMax != null &&
            rawMax.size.width > (rawDefault?.size?.width ?: 0)
        val raw = if (useMax) rawMax!! else rawDefault ?: rawMax!!
        val withJpeg = format != OutputFormat.RAW_DNG
        val jpeg = if (withJpeg) {
            val sizes = caps.sizes(ImageFormat.JPEG, raw.maxRes)
            val sameAspect = sizes.filter { abs(aspectOf(it) - aspectOf(raw.size)) < 0.02f }.maxByOrNull { it.width.toLong() * it.height }
            (sameAspect ?: sizes.firstOrNull())?.let { StreamSpec(ImageFormat.JPEG, it, raw.maxRes) }
        } else null
        val preview = previewSizeFor(aspectOf(raw.size))
        val candidates = ArrayList<SessionSpec>()
        candidates += SessionSpec(preview, listOfNotNull(raw, jpeg))
        if (jpeg != null) candidates += SessionSpec(preview, listOf(raw))
        if (raw.maxRes && rawDefault != null) candidates += SessionSpec(preview, listOfNotNull(rawDefault, caps.largestJpeg?.let { StreamSpec(ImageFormat.JPEG, it) }))
        return CaptureConfig(candidates, raw, raw, jpeg, OutputGeometry.AsCaptured,
            "RAW DNG ${fmtMp(raw.size)}" + if (jpeg != null) " + JPEG" else "")
    }

    private fun jpegConfig(stream: StreamSpec, geometry: OutputGeometry, desc: String, lim: String? = null): CaptureConfig {
        val preview = previewSizeFor(aspectOf(stream.size).let { if (stream.maxRes) aspectOf(stream.size) else it })
        val candidates = ArrayList<SessionSpec>()
        candidates += SessionSpec(preview, listOf(stream))
        if (stream.maxRes) {
            // Fallback when max-resolution mode can't be combined with the preview on this device.
            caps.largestJpeg?.let { candidates += SessionSpec(preview, listOf(StreamSpec(stream.format, it))) }
        }
        val smaller = caps.sizes(stream.format).filter { it.width < stream.size.width && abs(aspectOf(it) - aspectOf(stream.size)) < 0.02f }
            .maxByOrNull { it.width.toLong() * it.height }
        if (smaller != null) candidates += SessionSpec(preview, listOf(StreamSpec(stream.format, smaller)))
        return CaptureConfig(candidates, stream, null, null, geometry, desc, lim)
    }

    private fun yuvConfig(size: Size, geometry: OutputGeometry, desc: String, lim: String? = null, maxRes: Boolean = false): CaptureConfig {
        val st = StreamSpec(ImageFormat.YUV_420_888, size, maxRes)
        val preview = previewSizeFor(aspectOf(size))
        val candidates = ArrayList<SessionSpec>()
        candidates += SessionSpec(preview, listOf(st))
        // Fallbacks: progressively smaller YUV sizes of the same aspect.
        caps.sizes(ImageFormat.YUV_420_888).filter { it.width < size.width && abs(aspectOf(it) - aspectOf(size)) < 0.02f }
            .sortedByDescending { it.width.toLong() * it.height }.take(2)
            .forEach { candidates += SessionSpec(preview, listOf(StreamSpec(ImageFormat.YUV_420_888, it))) }
        return CaptureConfig(candidates, st, null, null, geometry, desc, lim)
    }
}
