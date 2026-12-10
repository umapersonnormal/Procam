package com.ultracamera.pro.capture

import androidx.annotation.StringRes
import com.ultracamera.pro.R

/** How a mode acquires frames. */
enum class Acquisition {
    /** Single frame straight from the ISP (JPEG/HEIC), or YUV when the output format needs it. */
    SINGLE,
    /** Burst of YUV frames merged by the computational pipeline. */
    YUV_BURST,
    /** RAW (+JPEG) capture, optionally stacked. */
    RAW,
    /** Continuous JPEG burst / sequence. */
    JPEG_BURST,
    /** Gyro-triggered sweep. */
    PANORAMA,
}

enum class ShootingMode(
    val id: String,
    @StringRes val label: Int,
    val acquisition: Acquisition,
    /** Folder name used when organizing by mode. */
    val folder: String,
    val showsProControls: Boolean = false,
) {
    AUTO("auto", R.string.mode_auto, Acquisition.YUV_BURST, "Auto"),
    PRO("pro", R.string.mode_pro, Acquisition.SINGLE, "Pro", showsProControls = true),
    PRO_RAW("raw", R.string.mode_raw, Acquisition.RAW, "RAW", showsProControls = true),
    HDR("hdr", R.string.mode_hdr, Acquisition.YUV_BURST, "HDR"),
    NIGHT("night", R.string.mode_night, Acquisition.YUV_BURST, "Noite"),
    PORTRAIT("portrait", R.string.mode_portrait, Acquisition.YUV_BURST, "Retrato"),
    LANDSCAPE("landscape", R.string.mode_landscape, Acquisition.YUV_BURST, "Paisagem"),
    MACRO("macro", R.string.mode_macro, Acquisition.YUV_BURST, "Macro", showsProControls = false),
    PANORAMA("panorama", R.string.mode_panorama, Acquisition.PANORAMA, "Panorama"),
    LONG_EXPOSURE("long_exposure", R.string.mode_long_exposure, Acquisition.YUV_BURST, "LongaExposicao"),
    ASTRO("astro", R.string.mode_astro, Acquisition.YUV_BURST, "Astro", showsProControls = true),
    SPORTS("sports", R.string.mode_sports, Acquisition.JPEG_BURST, "Movimento", showsProControls = true),
    HIGH_RES("high_res", R.string.mode_high_res, Acquisition.SINGLE, "AltaResolucao"),
    SR_8K("sr8k", R.string.mode_sr8k, Acquisition.YUV_BURST, "SR8K"),
    SEQUENCE("sequence", R.string.mode_sequence, Acquisition.JPEG_BURST, "Sequencia");

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: AUTO
    }
}
