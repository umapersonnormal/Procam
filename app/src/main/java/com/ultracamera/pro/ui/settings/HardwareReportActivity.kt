package com.ultracamera.pro.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.ImageFormat
import android.graphics.Typeface
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.ultracamera.pro.camera.CameraCaps
import com.ultracamera.pro.camera.LensCatalog
import com.ultracamera.pro.capture.CaptureConfigurator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Plain report of what Camera2 actually exposes on this device. This is the source of truth for
 * what the app can do (8K native or not, RAW, manual controls, lenses).
 */
class HardwareReportActivity : AppCompatActivity() {
    private var report = ""
    private lateinit var tv: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Relatório de hardware"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        val p = (12 * resources.displayMetrics.density).toInt()
        tv = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10.5f
            setTextIsSelectable(true)
            setPadding(p, p, p, p)
            text = "Lendo características das câmeras…"
        }
        setContentView(ScrollView(this).apply { addView(tv) })
        lifecycleScope.launch {
            report = withContext(Dispatchers.Default) { try { build() } catch (e: Exception) { "Erro: ${e.message}" } }
            tv.text = report
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Copiar").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        menu.add(0, 2, 0, "Compartilhar").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("hardware", report))
                Toast.makeText(this, "Copiado", Toast.LENGTH_SHORT).show()
            }
            2 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report), "Compartilhar"))
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun build(): String {
        val catalog = LensCatalog(this)
        val sb = StringBuilder()
        sb.append("Aparelho: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})\n")
        sb.append("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})  SoC: ")
        sb.append(if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE).append("\n\n")
        sb.append("LENTES SELECIONÁVEIS NO APP\n")
        for (l in catalog.lenses()) {
            sb.append("  ${l.label.padEnd(5)} câmera ${l.cameraId}")
            l.zoomRatio?.let { sb.append(" via zoom ${"%.2f".format(it)}x") }
            l.physicalId?.let { sb.append(" (física $it)") }
            sb.append("  ~${l.equivalentFocal.toInt()}mm eq.")
            l.aperture?.let { sb.append("  f/${"%.1f".format(it)}") }
            sb.append("  ${l.description}\n")
        }
        sb.append('\n')
        for (id in catalog.allCameraIdsWithPhysical()) {
            val c = catalog.safeCaps(id) ?: continue
            describe(sb, id, c)
        }
        return sb.toString()
    }

    private fun describe(sb: StringBuilder, id: String, c: CameraCaps) {
        val facing = when (c.facing) {
            CameraMetadata.LENS_FACING_BACK -> "traseira"
            CameraMetadata.LENS_FACING_FRONT -> "frontal"
            else -> "externa"
        }
        sb.append("══ Câmera $id ($facing) ══\n")
        sb.append("Nível de hardware: ${c.hardwareLevelName}\n")
        sb.append("Capacidades: ${c.capabilities.joinToString { CameraCaps.capabilityName(it) }}\n")
        if (c.physicalIds.isNotEmpty()) sb.append("Câmeras físicas: ${c.physicalIds.joinToString()}\n")
        sb.append("Orientação do sensor: ${c.sensorOrientation}°\n")
        c.physicalSize?.let { sb.append("Sensor: ${"%.2f".format(it.width)} × ${"%.2f".format(it.height)} mm") }
        c.pixelArray?.let { sb.append("  matriz ${it.width}×${it.height}") }
        sb.append("  ativa ${c.activeArray.width()}×${c.activeArray.height()}\n")
        c.pixelArrayMaxRes?.let { sb.append("Matriz em resolução máxima: ${it.width}×${it.height}\n") }
        c.binningFactor?.let { sb.append("Fator de binning: ${it.width}×${it.height}\n") }
        sb.append("Ultra-high-resolution sensor: ${if (c.ultraHighResolution) "sim" else "não"}\n")
        sb.append("Focais: ${c.focalLengths.joinToString { "%.2f mm".format(it) }} (≈${c.equivalentFocal.toInt()} mm eq.)\n")
        sb.append("Aberturas: ${c.apertures.joinToString { "f/%.1f".format(it) }}\n")
        sb.append("ISO: ${c.isoRange ?: "—"}  (analógico máx ${c.maxAnalogIso ?: "—"})\n")
        c.exposureRange?.let { sb.append("Exposição: ${it.lower} ns – ${"%.3f".format(it.upper / 1e9)} s\n") } ?: sb.append("Exposição manual: —\n")
        sb.append("EV: ${c.evRange} passo ${c.evStep}\n")
        sb.append("Foco mínimo: ${if (c.minFocusDistance > 0) "%.1f dioptrias (%.1f cm)".format(c.minFocusDistance, 100f / c.minFocusDistance) else "foco fixo"}\n")
        sb.append("Zoom: ${c.zoomRatioRange ?: "—"}  digital máx ${c.maxDigitalZoom}x\n")
        sb.append("OIS: ${if (c.hasOis) "sim" else "não"}  Flash: ${if (c.flashAvailable) "sim" else "não"}\n")
        sb.append("Regiões AE/AF/AWB: ${c.maxAeRegions}/${c.maxAfRegions}/${c.maxAwbRegions}\n")
        fun sizes(label: String, fmt: Int, maxRes: Boolean = false) {
            val s = c.sizes(fmt, maxRes)
            if (s.isNotEmpty()) sb.append("$label: ${s.take(6).joinToString { "${it.width}×${it.height}" }}${if (s.size > 6) " …(+${s.size - 6})" else ""}\n")
        }
        sizes("JPEG", ImageFormat.JPEG)
        sizes("YUV", ImageFormat.YUV_420_888)
        sizes("RAW", ImageFormat.RAW_SENSOR)
        if (Build.VERSION.SDK_INT >= 29) sizes("HEIC", ImageFormat.HEIC)
        sizes("JPEG (resolução máx.)", ImageFormat.JPEG, true)
        sizes("YUV (resolução máx.)", ImageFormat.YUV_420_888, true)
        sizes("RAW (resolução máx.)", ImageFormat.RAW_SENSOR, true)
        val high = c.highResSizes(ImageFormat.JPEG)
        if (high.isNotEmpty()) sb.append("JPEG alta res. (burst lento): ${high.joinToString { "${it.width}×${it.height}" }}\n")
        if (!c.isFront) {
            val conf = CaptureConfigurator(c)
            sb.append("8K nativo (7680×4320 sem ampliação): ${if (conf.supportsNative8k) "SIM" else "NÃO"}\n")
            (conf.native8kSource(ImageFormat.JPEG) ?: conf.native8kSource(ImageFormat.YUV_420_888))?.let { sb.append("  fonte: $it\n") }
        }
        sb.append('\n')
    }
}
