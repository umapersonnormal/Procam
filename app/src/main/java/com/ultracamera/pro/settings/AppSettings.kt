package com.ultracamera.pro.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.ultracamera.imaging.ColorProfile

/** Output file format. */
enum class OutputFormat(val id: String, val mime: String, val ext: String) {
    JPEG("jpeg", "image/jpeg", "jpg"),
    JPEG_MAX("jpeg_max", "image/jpeg", "jpg"),
    PNG("png", "image/png", "png"),
    HEIF("heif", "image/heic", "heic"),
    RAW_DNG("dng", "image/x-adobe-dng", "dng"),
    RAW_DNG_JPEG("dng_jpeg", "image/x-adobe-dng", "dng");

    val includesRaw get() = this == RAW_DNG || this == RAW_DNG_JPEG

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: JPEG
    }
}

/**
 * Requested output resolution. Concrete sizes are resolved against real hardware capabilities by
 * [com.ultracamera.pro.camera.ResolutionResolver]; "8K" is only native when the sensor can deliver it.
 */
enum class ResolutionChoice(val id: String) {
    UHD_8K("8k"),          // 7680x4320: native if possible, otherwise falls back to MAX (SR is a separate option)
    MAX_NATIVE("max"),     // largest native capture (including max-resolution sensor mode)
    BINNED_4_3("binned43"),// default-mode largest 4:3 (pixel-binned, best low-light SNR)
    WIDE_16_9("wide169"),  // largest 16:9 native
    SQUARE("square"),      // largest 1:1 crop
    SR_8K("sr8k");         // multi-frame super-resolution to 7680x4320 (labelled as upscaled)

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: UHD_8K
    }
}

enum class GridType(val id: String) { NONE("none"), THIRDS("thirds"), PHI("phi"), SQUARE("square"), DIAGONAL("diagonal");
    companion object { fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: THIRDS }
}

enum class FolderOrganization(val id: String) { NONE("none"), BY_MODE("mode"), BY_DATE("date");
    companion object { fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: BY_MODE }
}

/** Typed facade over SharedPreferences (keys are shared with the settings screen XML). */
class AppSettings(context: Context) {
    val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

    var format: OutputFormat
        get() = OutputFormat.fromId(prefs.getString(K_FORMAT, OutputFormat.JPEG.id))
        set(v) = prefs.edit().putString(K_FORMAT, v.id).apply()

    var resolution: ResolutionChoice
        get() = ResolutionChoice.fromId(prefs.getString(K_RESOLUTION, ResolutionChoice.UHD_8K.id))
        set(v) = prefs.edit().putString(K_RESOLUTION, v.id).apply()

    var profile: ColorProfile
        get() = ColorProfile.fromId(prefs.getString(K_PROFILE, ColorProfile.NATURAL.id))
        set(v) = prefs.edit().putString(K_PROFILE, v.id).apply()

    val jpegQuality: Int get() = prefs.getString(K_JPEG_QUALITY, "97")!!.toIntOrNull()?.coerceIn(70, 100) ?: 97
    val sharpness: Float get() = prefs.getInt(K_SHARPNESS, 100) / 100f
    val noiseReduction: Float get() = prefs.getInt(K_NR, 100) / 100f
    var aiEnhance: Boolean
        get() = prefs.getBoolean(K_AI, false)
        set(v) = prefs.edit().putBoolean(K_AI, v).apply()
    val aiStrength: Float get() = prefs.getInt(K_AI_STRENGTH, 60) / 100f
    val multiFrameAuto: Boolean get() = prefs.getBoolean(K_MFNR_AUTO, true)
    val mfnrFrames: Int get() = prefs.getString(K_MFNR_FRAMES, "6")!!.toIntOrNull() ?: 6
    val nightFrames: Int get() = prefs.getString(K_NIGHT_FRAMES, "10")!!.toIntOrNull() ?: 10
    val srFrames: Int get() = prefs.getString(K_SR_FRAMES, "8")!!.toIntOrNull() ?: 8
    val hdrBrackets: Int get() = prefs.getString(K_HDR_BRACKETS, "3")!!.toIntOrNull() ?: 3
    val rawStackFrames: Int get() = prefs.getString(K_RAW_STACK, "1")!!.toIntOrNull() ?: 1
    val saveOriginal: Boolean get() = prefs.getBoolean(K_SAVE_ORIGINAL, true)
    val mirrorFront: Boolean get() = prefs.getBoolean(K_MIRROR_FRONT, false)
    val shutterSound: Boolean get() = prefs.getBoolean(K_SHUTTER_SOUND, true)
    val haptics: Boolean get() = prefs.getBoolean(K_HAPTICS, true)
    val volumeKeyShutter: Boolean get() = prefs.getBoolean(K_VOLUME_KEYS, true)
    var grid: GridType
        get() = GridType.fromId(prefs.getString(K_GRID, GridType.THIRDS.id))
        set(v) = prefs.edit().putString(K_GRID, v.id).apply()
    val showLevel: Boolean get() = prefs.getBoolean(K_LEVEL, true)
    val showHistogram: Boolean get() = prefs.getBoolean(K_HISTOGRAM, true)
    val zebra: Boolean get() = prefs.getBoolean(K_ZEBRA, true)
    val zebraThreshold: Int get() = prefs.getInt(K_ZEBRA_THRESHOLD, 98)
    val focusPeaking: Boolean get() = prefs.getBoolean(K_PEAKING, true)
    val burstMax: Int get() = prefs.getString(K_BURST_MAX, "30")!!.toIntOrNull() ?: 30
    val sequenceCount: Int get() = prefs.getString(K_SEQ_COUNT, "10")!!.toIntOrNull() ?: 10
    val sequenceIntervalMs: Long get() = (prefs.getString(K_SEQ_INTERVAL, "0")!!.toFloatOrNull() ?: 0f).times(1000).toLong()
    val thermalProtection: Boolean get() = prefs.getBoolean(K_THERMAL, true)
    val portraitBlur: Float get() = prefs.getInt(K_PORTRAIT_BLUR, 55) / 100f
    val longExposureSeconds: Int get() = prefs.getString(K_LONG_EXP_SECONDS, "4")!!.toIntOrNull() ?: 4
    val longExposureTrails: Boolean get() = prefs.getBoolean(K_LONG_EXP_TRAILS, false)
    val srOutput: String get() = prefs.getString(K_SR_OUTPUT, "8k") ?: "8k"
    var storageTreeUri: String?
        get() = prefs.getString(K_STORAGE_TREE, null)
        set(v) = prefs.edit().putString(K_STORAGE_TREE, v).apply()
    val folderOrganization: FolderOrganization get() = FolderOrganization.fromId(prefs.getString(K_FOLDERS, FolderOrganization.BY_MODE.id))
    val sportsShutterNs: Long get() = 1_000_000_000L / (prefs.getString(K_SPORTS_SHUTTER, "1000")!!.toLongOrNull() ?: 1000L)

    var lastMode: String
        get() = prefs.getString(K_LAST_MODE, "auto") ?: "auto"
        set(v) = prefs.edit().putString(K_LAST_MODE, v).apply()
    var timerSeconds: Int
        get() = prefs.getInt(K_TIMER, 0)
        set(v) = prefs.edit().putInt(K_TIMER, v).apply()
    var flashMode: Int
        get() = prefs.getInt(K_FLASH, 0)
        set(v) = prefs.edit().putInt(K_FLASH, v).apply()
    var hdrSetting: Int // 0 off, 1 auto, 2 on (Auto mode)
        get() = prefs.getInt(K_HDR_SETTING, 1)
        set(v) = prefs.edit().putInt(K_HDR_SETTING, v).apply()

    companion object {
        const val K_FORMAT = "format"
        const val K_RESOLUTION = "resolution"
        const val K_PROFILE = "profile"
        const val K_JPEG_QUALITY = "jpeg_quality"
        const val K_SHARPNESS = "sharpness"
        const val K_NR = "noise_reduction"
        const val K_AI = "ai_enhance"
        const val K_AI_STRENGTH = "ai_strength"
        const val K_MFNR_AUTO = "mfnr_auto"
        const val K_MFNR_FRAMES = "mfnr_frames"
        const val K_NIGHT_FRAMES = "night_frames"
        const val K_SR_FRAMES = "sr_frames"
        const val K_SR_OUTPUT = "sr_output"
        const val K_HDR_BRACKETS = "hdr_brackets"
        const val K_RAW_STACK = "raw_stack"
        const val K_SAVE_ORIGINAL = "save_original"
        const val K_MIRROR_FRONT = "mirror_front"
        const val K_SHUTTER_SOUND = "shutter_sound"
        const val K_HAPTICS = "haptics"
        const val K_VOLUME_KEYS = "volume_keys"
        const val K_GRID = "grid"
        const val K_LEVEL = "level"
        const val K_HISTOGRAM = "histogram"
        const val K_ZEBRA = "zebra"
        const val K_ZEBRA_THRESHOLD = "zebra_threshold"
        const val K_PEAKING = "focus_peaking"
        const val K_BURST_MAX = "burst_max"
        const val K_SEQ_COUNT = "sequence_count"
        const val K_SEQ_INTERVAL = "sequence_interval"
        const val K_THERMAL = "thermal_protection"
        const val K_PORTRAIT_BLUR = "portrait_blur"
        const val K_LONG_EXP_SECONDS = "long_exposure_seconds"
        const val K_LONG_EXP_TRAILS = "long_exposure_trails"
        const val K_STORAGE_TREE = "storage_tree"
        const val K_FOLDERS = "folder_organization"
        const val K_SPORTS_SHUTTER = "sports_shutter"
        const val K_LAST_MODE = "last_mode"
        const val K_TIMER = "timer"
        const val K_FLASH = "flash"
        const val K_HDR_SETTING = "hdr_setting"
    }
}
