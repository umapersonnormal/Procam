package com.ultracamera.pro.storage

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.ultracamera.pro.settings.AppSettings

data class PhotoItem(
    val uri: Uri,
    val name: String,
    val mime: String,
    val dateTaken: Long,
    val size: Long,
    val width: Int,
    val height: Int,
    val folder: String,
)

/** Lists photos taken by this app (MediaStore folder and/or the user-selected folder). */
class PhotoRepository(private val context: Context, private val settings: AppSettings) {

    fun list(): List<PhotoItem> {
        val out = ArrayList<PhotoItem>()
        out += queryMediaStore()
        settings.storageTreeUri?.let { t -> try { out += listTree(Uri.parse(t)) } catch (_: Exception) {} }
        return out.sortedByDescending { it.dateTaken }
    }

    private fun queryMediaStore(): List<PhotoItem> {
        val list = ArrayList<PhotoItem>()
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.RELATIVE_PATH,
        )
        val sel = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("${MediaSaver.RELATIVE_ROOT}%")
        try {
            context.contentResolver.query(collection, projection, sel, args, "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val iMime = c.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val iTaken = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val iAdded = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val iW = c.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                val iH = c.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
                val iRel = c.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val rel = c.getString(iRel) ?: ""
                    val folder = rel.removePrefix(MediaSaver.RELATIVE_ROOT).trim('/').ifEmpty { "UltraCameraPro" }
                    val taken = c.getLong(iTaken).takeIf { it > 0 } ?: (c.getLong(iAdded) * 1000)
                    list += PhotoItem(
                        ContentUris.withAppendedId(collection, id), c.getString(iName) ?: "", c.getString(iMime) ?: "image/*",
                        taken, c.getLong(iSize), c.getInt(iW), c.getInt(iH), folder,
                    )
                }
            }
        } catch (_: SecurityException) {
        }
        return list
    }

    private fun listTree(tree: Uri): List<PhotoItem> {
        val root = DocumentFile.fromTreeUri(context, tree) ?: return emptyList()
        val out = ArrayList<PhotoItem>()
        fun walk(dir: DocumentFile, folder: String, depth: Int) {
            for (f in dir.listFiles()) {
                if (f.isDirectory && depth < 2) walk(f, f.name ?: folder, depth + 1)
                else if (f.isFile && (f.type?.startsWith("image/") == true || f.name?.endsWith(".dng", true) == true)) {
                    out += PhotoItem(f.uri, f.name ?: "", f.type ?: "image/*", f.lastModified(), f.length(), 0, 0, folder)
                }
            }
        }
        walk(root, root.name ?: "Pasta", 0)
        return out
    }

    fun latest(): PhotoItem? = list().firstOrNull()

    /** Deletes a photo we own; returns false when the platform requires user confirmation. */
    fun delete(item: PhotoItem): Boolean = try {
        if (DocumentFile.isDocumentUri(context, item.uri)) {
            DocumentFile.fromSingleUri(context, item.uri)?.delete() ?: false
        } else context.contentResolver.delete(item.uri, null, null) > 0
    } catch (e: SecurityException) {
        false
    }

    fun deleteRequest(item: PhotoItem) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        MediaStore.createDeleteRequest(context.contentResolver, listOf(item.uri)) else null
}
