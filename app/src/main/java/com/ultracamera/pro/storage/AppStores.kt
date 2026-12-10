package com.ultracamera.pro.storage

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Keeps the unprocessed reference frame of computational shots for before/after comparison.
 * Stored privately (not in the user's gallery) with a size cap; oldest entries are evicted.
 */
class OriginalsStore(context: Context, private val maxBytes: Long = 1_500_000_000L) {
    private val dir = File(context.filesDir, "originals").apply { mkdirs() }

    fun fileFor(displayName: String): File = File(dir, displayName.substringBeforeLast('.') + "_orig.jpg")

    fun has(displayName: String) = fileFor(displayName).exists()

    fun put(displayName: String, jpeg: ByteArray) {
        fileFor(displayName).writeBytes(jpeg)
        trim()
    }

    fun delete(displayName: String) { fileFor(displayName).delete() }

    private fun trim() {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= maxBytes) break
            total -= f.length()
            f.delete()
        }
    }
}

/**
 * Crash safety: before a computational shot is processed, its reference frame is written here.
 * If the process dies mid-processing, the next launch publishes the reference frame so the
 * moment is never lost.
 */
class PendingStore(context: Context) {
    private val dir = File(context.filesDir, "pending").apply { mkdirs() }

    data class Pending(val id: String, val jpeg: File, val meta: JSONObject)

    fun add(id: String, jpeg: ByteArray, meta: JSONObject) {
        File(dir, "$id.jpg").writeBytes(jpeg)
        File(dir, "$id.json").writeText(meta.toString())
    }

    fun remove(id: String) {
        File(dir, "$id.jpg").delete()
        File(dir, "$id.json").delete()
    }

    fun list(): List<Pending> = dir.listFiles { f -> f.extension == "json" }?.mapNotNull { j ->
        val id = j.nameWithoutExtension
        val jpg = File(dir, "$id.jpg")
        if (!jpg.exists()) { j.delete(); null } else try { Pending(id, jpg, JSONObject(j.readText())) } catch (e: Exception) { null }
    } ?: emptyList()
}
