package com.ultracamera.pro.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.ultracamera.pro.settings.AppSettings
import com.ultracamera.pro.settings.FolderOrganization
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedPhoto(val uri: Uri, val displayName: String, val mime: String, val location: String)

/**
 * Writes finished photos either to the shared MediaStore collection (DCIM/UltraCameraPro/...) or
 * to a user-chosen folder (Storage Access Framework tree). Items are written as "pending" so a
 * crash mid-write never leaves a truncated photo visible.
 */
class MediaSaver(private val context: Context, private val settings: AppSettings) {

    companion object {
        const val ROOT_FOLDER = "UltraCameraPro"
        val RELATIVE_ROOT = "${Environment.DIRECTORY_DCIM}/$ROOT_FOLDER"

        fun timestampName(prefix: String = "UCP", date: Date = Date()): String =
            prefix + "_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(date)
    }

    fun subfolder(modeFolder: String, date: Date = Date()): String? = when (settings.folderOrganization) {
        FolderOrganization.NONE -> null
        FolderOrganization.BY_MODE -> modeFolder
        FolderOrganization.BY_DATE -> SimpleDateFormat("yyyy-MM", Locale.US).format(date)
    }

    /**
     * Saves a file. [writer] streams the content. If [sourceFile] is given it is copied instead.
     */
    fun save(
        displayName: String,
        mime: String,
        subfolder: String?,
        dateTaken: Long = System.currentTimeMillis(),
        sourceFile: File? = null,
        writer: ((OutputStream) -> Unit)? = null,
    ): SavedPhoto {
        val tree = settings.storageTreeUri
        if (tree != null) {
            try {
                return saveToTree(Uri.parse(tree), displayName, mime, subfolder, sourceFile, writer)
            } catch (e: Exception) {
                // Permission revoked or folder deleted: fall back to the default location.
                settings.storageTreeUri = null
            }
        }
        return saveToMediaStore(displayName, mime, subfolder, dateTaken, sourceFile, writer)
    }

    private fun saveToMediaStore(
        name: String, mime: String, sub: String?, dateTaken: Long, sourceFile: File?, writer: ((OutputStream) -> Unit)?,
    ): SavedPhoto {
        val resolver = context.contentResolver
        val rel = if (sub != null) "$RELATIVE_ROOT/$sub" else RELATIVE_ROOT
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            put(MediaStore.Images.Media.DATE_TAKEN, dateTaken)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IllegalStateException("MediaStore insert failed")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                if (sourceFile != null) sourceFile.inputStream().use { it.copyTo(out, 1 shl 16) } else writer!!(out)
            } ?: throw IllegalStateException("Cannot open output")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return SavedPhoto(uri, name, mime, rel)
    }

    private fun saveToTree(
        treeUri: Uri, name: String, mime: String, sub: String?, sourceFile: File?, writer: ((OutputStream) -> Unit)?,
    ): SavedPhoto {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: throw IllegalStateException("Invalid folder")
        if (!root.canWrite()) throw SecurityException("Folder not writable")
        val dir = if (sub != null) root.findFile(sub)?.takeIf { it.isDirectory } ?: root.createDirectory(sub) ?: root else root
        val file = dir.createFile(mime, name) ?: throw IllegalStateException("Cannot create file")
        try {
            context.contentResolver.openOutputStream(file.uri)?.use { out ->
                if (sourceFile != null) sourceFile.inputStream().use { it.copyTo(out, 1 shl 16) } else writer!!(out)
            } ?: throw IllegalStateException("Cannot open output")
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        return SavedPhoto(file.uri, file.name ?: name, mime, (root.name ?: "Pasta") + (sub?.let { "/$it" } ?: ""))
    }
}
