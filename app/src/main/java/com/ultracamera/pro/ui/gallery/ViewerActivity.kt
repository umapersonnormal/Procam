package com.ultracamera.pro.ui.gallery

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import com.ultracamera.imaging.CropRect
import com.ultracamera.imaging.SuperResolution
import com.ultracamera.imaging.Version
import com.ultracamera.pro.R
import com.ultracamera.pro.UltraCameraApp
import com.ultracamera.pro.capture.Encoding
import com.ultracamera.pro.capture.PhotoMeta
import com.ultracamera.pro.settings.OutputFormat
import com.ultracamera.pro.storage.MediaSaver
import com.ultracamera.pro.storage.OriginalsStore
import com.ultracamera.pro.storage.PhotoItem
import com.ultracamera.pro.storage.PhotoRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date

/** Full-screen viewer: zoom, before/after, EXIF, share, export, save copy, delete. */
class ViewerActivity : AppCompatActivity() {

    private lateinit var uri: Uri
    private lateinit var image: ZoomImageView
    private lateinit var progress: ProgressBar
    private lateinit var title: TextView
    private var name = ""
    private var mime = "image/jpeg"
    private var size = 0L
    private var display: Bitmap? = null
    private var comparing = false
    private var pendingCopyFile: File? = null

    private val deleteLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) { OriginalsStore(this).delete(name); finish() }
    }

    private val createDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { target ->
        if (target == null) return@registerForActivityResult
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { i -> contentResolver.openOutputStream(target)?.use { o -> i.copyTo(o, 1 shl 16) } }
                    true
                } catch (e: Exception) { false }
            }
            toast(if (ok) getString(R.string.exported, target.lastPathSegment ?: "") else "Falha ao salvar cópia")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = intent.data ?: run { finish(); return }
        val dp = resources.displayMetrics.density
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()); fitsSystemWindows = true }
        image = ZoomImageView(this).apply {
            beforeLabel = getString(R.string.before); afterLabel = getString(R.string.after)
        }
        root.addView(image, FrameLayout.LayoutParams(-1, -1))
        progress = ProgressBar(this).apply { isIndeterminate = true }
        root.addView(progress, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x88000000.toInt())
            setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
        }
        top.addView(iconButton(R.drawable.ic_back, "Voltar") { finish() })
        title = TextView(this).apply {
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 13f
            maxLines = 2
        }
        top.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(0x88000000.toInt())
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
        }
        fun add(icon: Int, desc: String, action: () -> Unit) =
            bottom.addView(iconButton(icon, desc, action), LinearLayout.LayoutParams(0, -2, 1f))
        add(R.drawable.ic_share, getString(R.string.share)) { share() }
        add(R.drawable.ic_compare, getString(R.string.compare)) { toggleCompare() }
        add(R.drawable.ic_info, getString(R.string.info)) { showInfo() }
        add(R.drawable.ic_export, getString(R.string.export)) { exportMenu() }
        add(R.drawable.ic_delete, getString(R.string.delete)) { confirmDelete() }
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
        load()
    }

    private fun iconButton(icon: Int, desc: String, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        background = null
        contentDescription = desc
        tooltipText = desc
        val p = (10 * resources.displayMetrics.density).toInt()
        setPadding(p, p, p, p)
        setOnClickListener { action() }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun queryMeta() {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0) ?: ""
                    size = if (c.isNull(1)) 0 else c.getLong(1)
                }
            }
        } catch (_: Exception) {}
        mime = contentResolver.getType(uri) ?: if (name.endsWith(".dng", true)) "image/x-adobe-dng" else "image/jpeg"
    }

    private fun decode(maxSide: Int): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width; val h = info.size.height
            val longest = maxOf(w, h)
            if (maxSide in 1 until longest) {
                val k = maxSide.toFloat() / longest
                d.setTargetSize((w * k).toInt().coerceAtLeast(1), (h * k).toInt().coerceAtLeast(1))
            }
        }
    } catch (e: Exception) { null }

    private fun load() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { queryMeta() }
            val bmp = withContext(Dispatchers.IO) { decode(4096) }
            progress.visibility = View.GONE
            if (bmp == null) { title.text = "$name\n(não foi possível decodificar esta imagem)"; return@launch }
            display = bmp
            image.bitmap = bmp
            val upscaled = name.contains("_SR8K") || name.contains("_UPSCALED")
            image.badge = if (upscaled) getString(R.string.sr_label) else null
            val dims = withContext(Dispatchers.IO) { readDims() }
            title.text = buildString {
                append(name)
                append('\n')
                if (dims != null) append("${dims.first}×${dims.second} · ${"%.1f".format(dims.first * dims.second / 1e6)} MP · ")
                append("%.1f MB".format(size / 1e6))
                if (upscaled) append(" · ampliada (não nativa)")
            }
        }
    }

    private fun readDims(): Pair<Int, Int>? = try {
        contentResolver.openInputStream(uri)?.use { s ->
            val e = ExifInterface(s)
            val w = e.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
            val h = e.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
            if (w > 0 && h > 0) {
                if (e.rotationDegrees % 180 == 90) h to w else w to h
            } else null
        } ?: run {
            null
        }
    } catch (e: Exception) { null } ?: display?.let { null }

    // ---------------------------------------------------------------------------------------

    private fun share() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, getString(R.string.share)))
    }

    private fun toggleCompare() {
        if (comparing) { image.compareBitmap = null; comparing = false; return }
        val f = OriginalsStore(this).fileFor(name)
        if (!f.exists()) { toast(getString(R.string.no_original)); return }
        lifecycleScope.launch {
            val before = withContext(Dispatchers.IO) {
                try {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, info, _ ->
                        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val longest = maxOf(info.size.width, info.size.height)
                        if (longest > 4096) {
                            val k = 4096f / longest
                            d.setTargetSize((info.size.width * k).toInt(), (info.size.height * k).toInt())
                        }
                    }
                } catch (e: Exception) { null }
            }
            if (before == null) { toast(getString(R.string.no_original)); return@launch }
            val cur = display
            // The stored original is the unprocessed reference frame; crops (e.g. 16:9) can
            // differ from the final image, in which case comparison would be misleading.
            if (cur != null && kotlin.math.abs(before.width.toFloat() / before.height - cur.width.toFloat() / cur.height) > 0.02f) {
                toast("O original tem enquadramento diferente (${before.width}×${before.height}); comparação indisponível")
                return@launch
            }
            image.compareBitmap = before
            comparing = true
            toast("Arraste a linha para comparar: esquerda = quadro original, direita = resultado")
        }
    }

    private fun showInfo() {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { s -> exifText(ExifInterface(s)) } ?: "Sem dados"
                } catch (e: Exception) { "Sem EXIF legível (${e.message})" }
            }
            AlertDialog.Builder(this@ViewerActivity).setTitle(name).setMessage(text).setPositiveButton("OK", null).show()
        }
    }

    private fun exifText(e: ExifInterface): String {
        val rows = ArrayList<String>()
        fun add(label: String, tag: String, fmt: (String) -> String = { it }) {
            e.getAttribute(tag)?.takeIf { it.isNotBlank() }?.let { rows += "$label: ${fmt(it)}" }
        }
        rows += "Tipo: $mime"
        rows += "Tamanho: ${"%.2f".format(size / 1e6)} MB"
        add("Largura", ExifInterface.TAG_IMAGE_WIDTH)
        add("Altura", ExifInterface.TAG_IMAGE_LENGTH)
        add("Data", ExifInterface.TAG_DATETIME_ORIGINAL)
        add("Fabricante", ExifInterface.TAG_MAKE)
        add("Modelo", ExifInterface.TAG_MODEL)
        add("Lente", ExifInterface.TAG_LENS_MODEL)
        add("ISO", ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
        e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).takeIf { it > 0 }?.let {
            rows += "Exposição: " + if (it >= 0.5) "%.1f s".format(it) else "1/${(1 / it).toInt()} s"
        }
        e.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).takeIf { it > 0 }?.let { rows += "Abertura: f/%.1f".format(it) }
        e.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0).takeIf { it > 0 }?.let { rows += "Distância focal: %.2f mm".format(it) }
        add("Focal equiv. 35 mm", ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM) { "$it mm" }
        add("Flash", ExifInterface.TAG_FLASH) { if ((it.toIntOrNull() ?: 0) and 1 == 1) "disparou" else "não disparou" }
        add("Balanço de branco", ExifInterface.TAG_WHITE_BALANCE) { if (it == "1") "manual" else "automático" }
        add("Modo de exposição", ExifInterface.TAG_EXPOSURE_MODE) { if (it == "1") "manual" else "automático" }
        add("Orientação", ExifInterface.TAG_ORIENTATION)
        add("Software", ExifInterface.TAG_SOFTWARE)
        add("Descrição", ExifInterface.TAG_IMAGE_DESCRIPTION)
        e.latLong?.let { rows += "GPS: %.5f, %.5f".format(it[0], it[1]) }
        return rows.joinToString("\n")
    }

    // ---------------------------------------------------------------------------------------
    // Export

    private fun exportMenu() {
        val opts = arrayOf(
            getString(R.string.export_jpeg), getString(R.string.export_png), getString(R.string.export_heif),
            getString(R.string.export_upscale), getString(R.string.export_copy),
        )
        AlertDialog.Builder(this).setTitle(getString(R.string.export)).setItems(opts) { _, i ->
            when (i) {
                0 -> export(OutputFormat.JPEG_MAX, upscale = false)
                1 -> export(OutputFormat.PNG, upscale = false)
                2 -> export(OutputFormat.HEIF, upscale = false)
                3 -> confirmUpscale()
                4 -> createDoc.launch(name)
            }
        }.show()
    }

    private fun confirmUpscale() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.export_upscale))
            .setMessage("A imagem será ampliada por interpolação Lanczos com realce leve de bordas. Nenhum detalhe novo é inventado. " +
                "O arquivo resultante será rotulado como AMPLIADO (sufixo _UPSCALED8K e descrição EXIF) e não representa uma captura nativa em 8K.")
            .setPositiveButton("Ampliar") { _, _ -> export(OutputFormat.JPEG_MAX, upscale = true) }
            .setNegativeButton(getString(R.string.cancel), null).show()
    }

    private fun export(format: OutputFormat, upscale: Boolean) {
        val app = application as UltraCameraApp
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                try {
                    val bmp = decode(0) ?: return@withContext "Não foi possível decodificar a imagem"
                    var frame = Encoding.bitmapToYuv(bmp)
                    bmp.recycle()
                    val srcW = frame.width; val srcH = frame.height
                    var note = ""
                    if (upscale) {
                        val landscape = srcW >= srcH
                        val longSide = maxOf(srcW, srcH)
                        if (longSide >= 7680) return@withContext "A imagem já tem ${srcW}×${srcH}: nada a ampliar"
                        val k = 7680.0 / longSide
                        val ow = if (landscape) 7680 else ((srcW * k).toInt() and 1.inv())
                        val oh = if (landscape) ((srcH * k).toInt() and 1.inv()) else 7680
                        frame = SuperResolution().upscaleSingle(frame, CropRect(0, 0, srcW, srcH), ow, oh)
                        note = " | SINGLE-IMAGE UPSCALE ${srcW}x${srcH} -> ${ow}x${oh} (INTERPOLATED, NOT A NATIVE CAPTURE)"
                    }
                    val origExif = try { contentResolver.openInputStream(uri)?.use { ExifInterface(it) } } catch (e: Exception) { null }
                    val meta = PhotoMeta(
                        date = Date(),
                        exposureNs = origExif?.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)?.takeIf { it > 0 }?.let { (it * 1e9).toLong() },
                        iso = origExif?.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)?.takeIf { it > 0 },
                        fNumber = origExif?.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)?.takeIf { it > 0 }?.toFloat(),
                        focalMm = origExif?.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)?.takeIf { it > 0 }?.toFloat(),
                        description = "${Version.NAME} | export of $name$note",
                    )
                    val tmp = File(cacheDir, "export_${System.currentTimeMillis()}")
                    var ext: String
                    var outMime: String
                    when (format) {
                        OutputFormat.PNG -> { Encoding.encodeToFile(frame, format, 100, tmp, meta); ext = "png"; outMime = "image/png" }
                        OutputFormat.HEIF -> {
                            if (Encoding.encodeHeif(frame, 95, tmp, meta)) { ext = "heic"; outMime = "image/heic" }
                            else { Encoding.encodeToFile(frame, OutputFormat.JPEG_MAX, 100, tmp, meta); ext = "jpg"; outMime = "image/jpeg"; note += " (HEIF indisponível: salvo em JPEG)" }
                        }
                        else -> { Encoding.encodeToFile(frame, OutputFormat.JPEG_MAX, 100, tmp, meta); ext = "jpg"; outMime = "image/jpeg" }
                    }
                    val base = name.substringBeforeLast('.')
                    val outName = base + (if (upscale) "_UPSCALED8K" else "_export") + "." + ext
                    val saved = MediaSaver(this@ViewerActivity, app.settings).save(outName, outMime, "Exportadas", sourceFile = tmp)
                    tmp.delete()
                    getString(R.string.exported, "${saved.displayName} (${frame.width}×${frame.height})") +
                        if (note.contains("HEIF indisponível")) " — HEIF indisponível neste aparelho, salvo em JPEG" else ""
                } catch (e: OutOfMemoryError) {
                    "Memória insuficiente para exportar esta imagem"
                } catch (e: Exception) {
                    "Falha na exportação: ${e.message}"
                }
            }
            progress.visibility = View.GONE
            toast(result)
        }
    }

    // ---------------------------------------------------------------------------------------

    private fun confirmDelete() {
        AlertDialog.Builder(this).setMessage(getString(R.string.delete_confirm))
            .setPositiveButton(getString(R.string.delete)) { _, _ -> delete() }
            .setNegativeButton(getString(R.string.cancel), null).show()
    }

    private fun delete() {
        val app = application as UltraCameraApp
        val repo = PhotoRepository(this, app.settings)
        val item = PhotoItem(uri, name, mime, 0, size, 0, 0, "")
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { repo.delete(item) }
            if (ok) { OriginalsStore(this@ViewerActivity).delete(name); finish(); return@launch }
            val req = try { repo.deleteRequest(item) } catch (e: Exception) { null }
            if (req != null) deleteLauncher.launch(IntentSenderRequest.Builder(req.intentSender).build())
            else toast("Não foi possível excluir esta foto")
        }
    }
}
