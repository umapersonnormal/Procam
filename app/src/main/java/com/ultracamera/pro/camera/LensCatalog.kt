package com.ultracamera.pro.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Log
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A selectable lens. It is either opened directly ([cameraId] with null [zoomRatio]) or reached
 * through the logical multi-camera's zoom ratio (the ISP switches to the right physical module,
 * which is how most OEMs, Samsung included, expose secondary lenses to third-party apps).
 */
data class Lens(
    val cameraId: String,
    val facing: Int,
    /** Relative magnification vs the main back camera, e.g. 0.6, 1.0, 3.0. */
    val magnification: Float,
    /** If set, select this lens by applying CONTROL_ZOOM_RATIO on [cameraId]. */
    val zoomRatio: Float?,
    val physicalId: String?,
    val equivalentFocal: Float,
    val aperture: Float?,
    val description: String,
) {
    val label: String
        get() = if (magnification < 0.95f) String.format(java.util.Locale.US, "%.1fx", magnification).replace(".0x", "x")
        else if (abs(magnification - magnification.roundToInt()) < 0.05f) "${magnification.roundToInt()}x"
        else String.format(java.util.Locale.US, "%.1fx", magnification)

    val isFront get() = facing == CameraMetadata.LENS_FACING_FRONT
}

class LensCatalog(private val context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val capsCache = HashMap<String, CameraCaps>()

    fun caps(id: String): CameraCaps = capsCache.getOrPut(id) { CameraCaps(id, manager.getCameraCharacteristics(id)) }

    val cameraIds: List<String> get() = try { manager.cameraIdList.toList() } catch (e: Exception) { emptyList() }

    /** All lenses usable for still photography, back lenses sorted by magnification, then front. */
    fun lenses(): List<Lens> {
        val ids = cameraIds
        val backIds = ids.filter { safeCaps(it)?.facing == CameraMetadata.LENS_FACING_BACK && isBackwardCompatible(it) }
        val frontIds = ids.filter { safeCaps(it)?.facing == CameraMetadata.LENS_FACING_FRONT && isBackwardCompatible(it) }
        val out = ArrayList<Lens>()
        val main = backIds.firstOrNull()
        if (main != null) {
            val mc = caps(main)
            val mainEq = mc.equivalentFocal
            out += Lens(main, mc.facing, 1f, null, null, mainEq, mc.aperture, "Principal (${mc.id})")
            val zr = mc.zoomRatioRange
            // Physical modules of the main logical camera, reachable via zoom ratio.
            for (pid in mc.physicalIds) {
                val pc = safeCaps(pid) ?: continue
                val mag = pc.equivalentFocal / mainEq
                if (abs(mag - 1f) < 0.15f) continue
                val viaZoom = zr != null && mag >= zr.lower - 0.02f && mag <= zr.upper
                if (viaZoom) {
                    out += Lens(main, mc.facing, mag, mag.coerceAtLeast(zr!!.lower), pid, pc.equivalentFocal, pc.aperture,
                        "Físico $pid via zoom (${String.format(java.util.Locale.US, "%.0f", pc.equivalentFocal)} mm eq.)")
                }
            }
            // Ultra-wide via zoom ratio even if physical IDs are hidden.
            if (zr != null && zr.lower < 0.95f && out.none { it.magnification < 0.95f }) {
                out += Lens(main, mc.facing, zr.lower, zr.lower, null, mainEq * zr.lower, null, "Ultra-wide via zoom")
            }
            // Separately openable back cameras.
            for (id in backIds.drop(1)) {
                val c = caps(id)
                val mag = c.equivalentFocal / mainEq
                if (out.any { abs(it.magnification - mag) / mag < 0.12f }) continue
                out += Lens(id, c.facing, mag, null, null, c.equivalentFocal, c.aperture, "Câmera $id")
            }
        }
        val backSorted = out.sortedBy { it.magnification }
        val fronts = frontIds.map {
            val c = caps(it)
            Lens(it, c.facing, 1f, null, null, c.equivalentFocal, c.aperture, "Frontal ($it)")
        }
        return backSorted + fronts
    }

    /** All camera ids including hidden physical ones, for the hardware report and explicit selection. */
    fun allCameraIdsWithPhysical(): List<String> {
        val set = LinkedHashSet<String>()
        for (id in cameraIds) {
            set += id
            safeCaps(id)?.physicalIds?.let { set.addAll(it) }
        }
        return set.toList()
    }

    fun safeCaps(id: String): CameraCaps? = try { caps(id) } catch (e: Exception) {
        Log.w("LensCatalog", "No characteristics for $id: ${e.message}")
        null
    }

    private fun isBackwardCompatible(id: String): Boolean =
        safeCaps(id)?.hasCap(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) == true
}
