package com.ultracamera.pro.ui.gallery

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.ultracamera.pro.R
import com.ultracamera.pro.UltraCameraApp
import com.ultracamera.pro.storage.PhotoItem
import com.ultracamera.pro.storage.PhotoRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Grid of the photos taken by the app, filterable by folder (mode/date subfolders). */
class GalleryActivity : AppCompatActivity() {

    private lateinit var repo: PhotoRepository
    private lateinit var grid: RecyclerView
    private lateinit var empty: TextView
    private lateinit var folderRow: LinearLayout
    private var all: List<PhotoItem> = emptyList()
    private var folder: String? = null
    private val adapter = Adapter()
    private val cache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { load() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = PhotoRepository(this, (application as UltraCameraApp).settings)
        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.surface))
            fitsSystemWindows = true
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), 0)
        }
        bar.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_back)
            background = null
            contentDescription = "Voltar"
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = getString(R.string.gallery)
            textSize = 20f
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setPadding((8 * dp).toInt(), 0, 0, 0)
        })
        root.addView(bar)
        folderRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding((8 * dp).toInt(), (6 * dp).toInt(), 0, (6 * dp).toInt()) }
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(folderRow) })
        val frame = FrameLayout(this)
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(context, 3)
            adapter = this@GalleryActivity.adapter
            setHasFixedSize(true)
        }
        empty = TextView(this).apply {
            text = getString(R.string.no_photos)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        frame.addView(grid, FrameLayout.LayoutParams(-1, -1))
        frame.addView(empty, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        // Photos the app itself created are always visible; the permission only matters for
        // photos created before a reinstall.
        if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED && !asked) {
            asked = true
            permission.launch(perm)
        } else load()
    }

    private var asked = false

    private fun load() {
        lifecycleScope.launch {
            all = withContext(Dispatchers.IO) { repo.list() }
            buildFolders()
            applyFilter()
        }
    }

    private fun buildFolders() {
        folderRow.removeAllViews()
        val folders = all.map { it.folder }.distinct().sorted()
        if (folder != null && folder !in folders) folder = null
        fun chip(label: String, value: String?) = TextView(this).apply {
            text = label
            setTextAppearance(R.style.CamChip)
            setBackgroundResource(R.drawable.chip_bg)
            isSelected = value == folder
            val lp = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (6 * resources.displayMetrics.density).toInt() }
            layoutParams = lp
            val p = (10 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, p / 2)
            setTextColor(ContextCompat.getColor(context, if (isSelected) R.color.accent else R.color.text_primary))
            setOnClickListener { folder = value; buildFolders(); applyFilter() }
        }
        folderRow.addView(chip(getString(R.string.all_folders) + " (${all.size})", null))
        for (f in folders) folderRow.addView(chip("$f (${all.count { it.folder == f }})", f))
    }

    private fun applyFilter() {
        val items = if (folder == null) all else all.filter { it.folder == folder }
        adapter.items = items
        adapter.notifyDataSetChanged()
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private inner class Holder(val image: ImageView, val badge: TextView, val box: FrameLayout) : RecyclerView.ViewHolder(box) {
        var job: Job? = null
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        var items: List<PhotoItem> = emptyList()
        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val size = parent.width / 3
            val box = FrameLayout(parent.context).apply { layoutParams = ViewGroup.LayoutParams(-1, if (size > 0) size else 300) }
            val img = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setPadding(2, 2, 2, 2)
                setBackgroundColor(ContextCompat.getColor(context, R.color.surface_2))
            }
            val badge = TextView(parent.context).apply {
                textSize = 10f
                setTextColor(ContextCompat.getColor(context, R.color.accent))
                setBackgroundColor(0x99000000.toInt())
                setPadding(8, 2, 8, 2)
            }
            box.addView(img, FrameLayout.LayoutParams(-1, -1))
            box.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
            return Holder(img, badge, box)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val item = items[position]
            h.job?.cancel()
            h.badge.text = badgeFor(item)
            h.badge.visibility = if (h.badge.text.isEmpty()) View.GONE else View.VISIBLE
            val key = item.uri.toString()
            val cached = cache.get(key)
            if (cached != null) h.image.setImageBitmap(cached) else {
                h.image.setImageDrawable(null)
                h.job = lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) {
                        try { contentResolver.loadThumbnail(item.uri, Size(256, 256), null) } catch (e: Exception) { null }
                    }
                    if (bmp != null) { cache.put(key, bmp); h.image.setImageBitmap(bmp) }
                }
            }
            h.box.setOnClickListener {
                startActivity(Intent(this@GalleryActivity, ViewerActivity::class.java).setData(item.uri))
            }
        }
    }

    private fun badgeFor(item: PhotoItem): String = when {
        item.name.contains("_SR8K") || item.name.contains("_UPSCALED") -> "SR (ampliada)"
        item.name.endsWith(".dng", true) -> "RAW"
        item.name.endsWith(".heic", true) -> "HEIF"
        item.name.endsWith(".png", true) -> "PNG"
        else -> ""
    }
}
