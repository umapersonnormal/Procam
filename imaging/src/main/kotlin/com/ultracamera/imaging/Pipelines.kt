package com.ultracamera.imaging

import kotlin.math.max
import kotlin.math.min

/** Shared finishing options for every pipeline. */
data class FinishOptions(
    val profile: ColorProfile = ColorProfile.NATURAL,
    /** 0..1 strength of region-aware "AI" enhancement (0 = off). */
    val aiStrength: Float = 0f,
    val scene: SceneType = SceneType.GENERAL,
    /** Sharpening multiplier set by the user (0 = none, 1 = profile default, 2 = strong). */
    val sharpness: Float = 1f,
    /** Extra spatial noise reduction multiplier (0..2). */
    val noiseReduction: Float = 1f,
)

/** A processed image plus human-readable notes describing exactly what was done. */
class PipelineOutput(val frame: YuvFrame, val notes: List<String>, val isUpscaled: Boolean = false)

/**
 * High-level computational photography pipelines. Each pipeline documents its steps in
 * [PipelineOutput.notes] (written to EXIF/XMP descriptions by the app).
 */
object Pipelines {

    /** Common finishing: residual denoise, region-aware enhancement, sharpening, profile. */
    fun finish(img: YuvFrame, o: FinishOptions, notes: MutableList<String>, mergedFrames: Float = 1f): YuvFrame {
        val sigma = Stats.estimateNoiseSigma(img.y, img.width, img.height)
        // Residual luma NR only where noise is clearly visible; strength scales with sigma.
        val nr = (o.noiseReduction * ((sigma - 1.2f) / 4f)).coerceIn(0f, 0.8f)
        if (nr > 0.02f) {
            Denoise.luma(img, sigma, nr)
            notes += "luma NR %.2f (σ=%.1f)".format(nr, sigma)
        }
        val sharpen = o.profile.sharpen * o.sharpness / max(1f, mergedFrames / 4f + 0.75f) +
            if (mergedFrames > 1.5f) 0.05f * o.sharpness else 0f
        SceneEnhancer().enhance(img, o.scene, o.aiStrength, sigma, sharpen)
        if (o.aiStrength > 0f) notes += "scene-aware enhance (${o.scene.name.lowercase()}, %.0f%%)".format(o.aiStrength * 100)
        if (!o.profile.isIdentity) {
            o.profile.apply(img)
            notes += "profile ${o.profile.id}"
        }
        return img
    }

    /** Single frame: finishing only. */
    fun single(frame: YuvFrame, o: FinishOptions): PipelineOutput {
        val notes = mutableListOf("single frame")
        return PipelineOutput(finish(frame, o, notes), notes)
    }

    /** Multi-frame noise reduction (used by Auto/Landscape/Macro/Portrait/High-res). */
    fun multiFrame(frames: List<YuvFrame>, o: FinishOptions, progress: ProgressListener = ProgressListener.NONE): PipelineOutput {
        if (frames.size == 1) return single(frames[0], o)
        val merger = BurstMerger()
        val r = merger.merge(frames, progress = progress)
        val notes = mutableListOf("multi-frame merge of ${frames.size} frames (aligned, robust)")
        val img = r.image.toFrame()
        return PipelineOutput(finish(img, o, notes, frames.size.toFloat()), notes)
    }

    /** Night mode: robust merge + local tone mapping (shadow lift) + chroma NR. */
    fun night(
        frames: List<YuvFrame>,
        o: FinishOptions,
        astro: Boolean = false,
        progress: ProgressListener = ProgressListener.NONE,
    ): PipelineOutput {
        val merger = BurstMerger(robustness = if (astro) 3.5f else 3f)
        val r = merger.merge(frames, progress = progress)
        val notes = mutableListOf(
            (if (astro) "astro stack" else "night stack") + " of ${frames.size} frames",
        )
        val mean = r.image.y.data.let { d -> var s = 0.0; var i = 0; while (i < d.size) { s += d[i]; i += 7 }; (s / (d.size / 7)).toFloat() }
        val target = if (astro) min(85f, max(mean, 55f)) else min(118f, max(mean * 1.6f, 85f))
        ToneMapping.apply(
            r.image,
            ToneMapping.Params(
                targetMean = target,
                maxGain = if (astro) 2.5f else 3.5f,
                localCompression = if (astro) 0.15f else 0.32f,
                shadowLift = if (astro) 0.1f else 0.25f,
                shoulder = 205f,
            ),
        )
        notes += "local tone mapping (target mean %.0f)".format(target)
        val img = r.image.toFrame()
        if (astro) {
            Denoise.hotPixels(img)
            notes += "hot-pixel removal"
        }
        val sigma = Stats.estimateNoiseSigma(img.y, img.width, img.height)
        Denoise.chroma(img, sigma, 0.85f, 4)
        val fo = o.copy(scene = if (o.scene == SceneType.GENERAL) SceneType.NIGHT else o.scene)
        return PipelineOutput(finish(img, fo, notes, frames.size.toFloat()), notes)
    }

    /**
     * HDR: exposure brackets are aligned (after histogram-matching to the reference), warped and
     * fused with de-ghosting. [extraReferenceFrames] (additional EV0 frames) are merged first to
     * reduce noise in the reference.
     */
    fun hdr(
        brackets: List<YuvFrame>,
        referenceIndex: Int,
        o: FinishOptions,
        progress: ProgressListener = ProgressListener.NONE,
    ): PipelineOutput {
        val ref = brackets[referenceIndex]
        val w = ref.width
        val h = ref.height
        val refHist = Stats.histogram(ref.y, w, h, 4)
        val refPyr = LumaPyramid.build(ref.y, w, h)
        val aligner = Aligner()
        val aligned = brackets.mapIndexed { i, f ->
            progress.onProgress("align", i.toFloat() / brackets.size * 0.4f)
            if (i == referenceIndex) f else {
                val lut = Stats.histogramMatchLut(Stats.histogram(f.y, w, h, 4), refHist)
                val field = aligner.align(refPyr, LumaPyramid.build(f.y, w, h, lut = lut))
                Aligner.warp(f, field)
            }
        }
        val fused = ExposureFusion().fuse(aligned, referenceIndex) { s, f -> progress.onProgress(s, 0.4f + f * 0.5f) }
        // Restore a touch of global contrast lost by fusion (keeps the look natural, not flat).
        val img = fused.toFrame()
        ToneMapping.applyLut(img, ToneMapping.sCurve(0.12f))
        val notes = mutableListOf("HDR exposure fusion of ${brackets.size} brackets (aligned, de-ghosted)")
        return PipelineOutput(finish(img, o, notes, 1.5f), notes)
    }

    /**
     * Multi-frame super-resolution to an explicit output size. The output is flagged as upscaled.
     */
    fun superResolution(
        frames: List<YuvFrame>,
        crop: CropRect,
        outW: Int,
        outH: Int,
        o: FinishOptions,
        progress: ProgressListener = ProgressListener.NONE,
    ): PipelineOutput {
        val merger = BurstMerger()
        val r = merger.merge(frames, progress = { s, f -> progress.onProgress(s, f * 0.4f) })
        val sr = SuperResolution().reconstruct(
            frames, r.referenceIndex, r.image, r.fields, crop, outW, outH,
            progress = { s, f -> progress.onProgress(s, 0.4f + f * 0.5f) },
        )
        val notes = mutableListOf(
            "multi-frame super-resolution from ${frames.size} frames of ${frames[0].width}x${frames[0].height}",
            "crop ${crop.width}x${crop.height} -> ${outW}x$outH (scale %.2fx)".format(outW.toFloat() / crop.width),
            "sub-pixel coverage %.0f%%, mean hand motion %.1f px".format(sr.coverage * 100, sr.meanShift),
        )
        // SR output already includes its own reconstruction sharpening: halve profile sharpening.
        val fo = o.copy(sharpness = o.sharpness * 0.5f)
        return PipelineOutput(finish(sr.frame, fo, notes, frames.size.toFloat()), notes, isUpscaled = true)
    }

    /** Long exposure simulation: plain average (silky motion) or lighten blend (light trails). */
    fun longExposure(
        frames: List<YuvFrame>,
        align: Boolean,
        lightTrails: Boolean,
        o: FinishOptions,
        progress: ProgressListener = ProgressListener.NONE,
    ): PipelineOutput {
        val merger = BurstMerger()
        val notes = mutableListOf<String>()
        val img = if (lightTrails) {
            notes += "light-trail (lighten) blend of ${frames.size} frames"
            merger.lightenMerge(frames, align)
        } else {
            notes += "long-exposure average of ${frames.size} frames" + if (align) " (stabilized)" else ""
            merger.merge(frames, referenceIndex = 0, globalOnly = true, plainAverage = true, progress = progress).image.toFrame()
        }
        return PipelineOutput(finish(img, o, notes, 2f), notes)
    }
}
