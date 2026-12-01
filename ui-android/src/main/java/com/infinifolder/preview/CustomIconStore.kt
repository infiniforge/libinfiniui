package com.infinifolder.preview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.infinifolder.archive.ArchiveMimeTypes
import com.infinifolder.model.ResourceMetadata
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages custom icons for MIME types (applied across all files of that MIME type)
 * and helper utilities for encoding/decoding custom icons in `.lnk` shortcut files.
 */
class CustomIconStore(baseDir: File) {
    private val iconsDir = File(baseDir, "mime_icons").apply { mkdirs() }
    private val indexFile = File(iconsDir, "index.json")
    private val mimeToFileName = ConcurrentHashMap<String, String>()
    private val mimeBitmaps = ConcurrentHashMap<String, Bitmap>()
    private val mimeBitmapStamps = ConcurrentHashMap<String, String>()

    private var indexStamp = ""
    val revision: String get() = if(indexFile.isFile)"${java.nio.file.Files.getLastModifiedTime(indexFile.toPath())}:${indexFile.length()}" else "missing"
    init {
        loadIndex()
    }

    private fun loadIndex() {
        try {
            val updated = linkedMapOf<String, String>()
            if (indexFile.isFile) {
                val json = JSONObject(indexFile.readText(Charsets.UTF_8))
                val keys = json.keys()
                while (keys.hasNext()) {
                    val rawKey = keys.next()
                    val key = normalizeMimeKey(rawKey)
                    val fileName = json.optString(rawKey, "")
                    if (rawKey.isNotBlank() && fileName.isNotEmpty()) updated[key] = fileName
                }
            }
            val changedKeys = (mimeToFileName.keys + updated.keys).filter { key ->
                mimeToFileName[key] != updated[key]
            }
            changedKeys.forEach { key ->
                val fileName = updated[key]
                if (fileName == null) {
                    mimeToFileName.remove(key)
                    mimeBitmapStamps.remove(key)
                } else {
                    mimeToFileName[key] = fileName
                }
                mimeBitmaps.remove(key)
            }
            updated.keys.forEach(::refreshMimeBitmapStamp)
            mimeBitmapStamps.keys.filter { it !in updated }.forEach(mimeBitmapStamps::remove)
            indexStamp = revision
        } catch (_: Exception) {}
    }
    @Synchronized private fun refreshIndex() { if (indexStamp != revision) loadIndex() }
    private fun safeFile(name:String):File? = File(iconsDir,name).takeIf {it.canonicalPath.startsWith(iconsDir.canonicalPath+File.separator)}
    private fun mimeFileStamp(key: String): String {
        val file = mimeToFileName[key]?.let(::safeFile)?.takeIf { it.isFile } ?: return "missing"
        return runCatching { "${file.length()}:${java.nio.file.Files.getLastModifiedTime(file.toPath())}" }
            .getOrDefault("${file.length()}:${file.lastModified()}")
    }
    private fun refreshMimeBitmapStamp(key: String) {
        val stamp = mimeFileStamp(key)
        val previous = mimeBitmapStamps.put(key, stamp)
        if (previous != null && previous != stamp) mimeBitmaps.remove(key)
    }
    @Synchronized fun clearMimeIcon(mimeKey: String) {
        refreshIndex()
        val key = normalizeMimeKey(mimeKey)
        mimeToFileName.remove(key)?.let { safeFile(it)?.delete() }
        mimeBitmaps.remove(key)
        mimeBitmapStamps.remove(key)
        saveIndex()
    }

    @Synchronized
    private fun saveIndex() {
        try {
            iconsDir.mkdirs()
            val json = JSONObject()
            for ((k, v) in mimeToFileName) {
                json.put(k, v)
            }
            val temp = File.createTempFile("mime-index-", ".json", iconsDir)
            try { temp.writeText(json.toString(2)); check(temp.renameTo(indexFile)); indexStamp = revision }
            finally { temp.delete() }
        } catch (_: Exception) {}
    }

    @Synchronized
    fun setMimeIcon(mimeKey: String, extension: String, bytes: ByteArray, decodedBitmap: Bitmap? = null): File {
        refreshIndex()
        iconsDir.mkdirs()
        val normalizedMime = normalizeMimeKey(mimeKey)
        val cleanExt = extension.lowercase().trimStart('.').ifEmpty { "png" }
        val safeStem = normalizedMime.replace(Regex("[^a-z0-9._-]"), "_")
        val fileName = "${safeStem}.${cleanExt}"
        val previousName = mimeToFileName[normalizedMime]
        if (previousName != null && previousName != fileName) {
            try { safeFile(previousName)?.delete() } catch (_: Exception) {}
        }
        val outFile = File(iconsDir, fileName)
        outFile.writeBytes(bytes)
        mimeToFileName[normalizedMime] = fileName
        mimeBitmapStamps[normalizedMime] = mimeFileStamp(normalizedMime)
        if (decodedBitmap != null) {
            mimeBitmaps[normalizedMime] = decodedBitmap
        } else {
            val bmp = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } catch (_: Throwable) { null }
            if (bmp != null) {
                mimeBitmaps[normalizedMime] = bmp
            } else {
                mimeBitmaps.remove(normalizedMime)
            }
        }
        saveIndex()
        return outFile
    }

    fun getCachedMimeBitmap(mimeKey: String): Bitmap? {
        refreshIndex()
        val key = normalizeMimeKey(mimeKey)
        refreshMimeBitmapStamp(key)
        return mimeBitmaps[key]
    }

    fun getMimeIconBitmap(mimeKey: String, fallbackDecoder: ((File) -> Bitmap?)? = null): Bitmap? {
        refreshIndex()
        val normalizedMime = normalizeMimeKey(mimeKey)
        refreshMimeBitmapStamp(normalizedMime)
        mimeBitmaps[normalizedMime]?.let { return it }
        val file = getMimeIconFile(normalizedMime) ?: return null
        val decoded = (try { BitmapFactory.decodeFile(file.absolutePath) } catch (_: Throwable) { null })
            ?: fallbackDecoder?.invoke(file)
        if (decoded != null) {
            mimeBitmaps[normalizedMime] = decoded
            mimeBitmapStamps[normalizedMime] = mimeFileStamp(normalizedMime)
        }
        return decoded
    }

    fun getMimeIconFile(mimeKey: String): File? {
        refreshIndex()
        val normalizedMime = normalizeMimeKey(mimeKey)
        val fileName = mimeToFileName[normalizedMime] ?: return null
        val file = safeFile(fileName) ?: return null
        return if (file.isFile) file else null
    }

    fun hasMimeIcon(mimeKey: String): Boolean {
        refreshIndex()
        val normalizedMime = normalizeMimeKey(mimeKey)
        refreshMimeBitmapStamp(normalizedMime)
        return mimeBitmaps.containsKey(normalizedMime) || getMimeIconFile(normalizedMime) != null
    }

    companion object {
        fun normalizeMimeKey(mimeType: String): String =
            com.infinifolder.mime.MimeRegistry.normalize(mimeType)

        /**
         * Resolves a canonical MIME key for a file's metadata so all files of the same
         * type share the same custom icon.
         */
        fun resolveMimeKey(metadata: ResourceMetadata): String =
            resolveMimeKey(metadata.name, metadata.mimeType)

        fun resolveMimeKey(name: String, mimeType: String?): String = com.infinifolder.mime.MimeRegistry.effective(name, mimeType)

        fun encodeBitmapToPngBytes(bitmap: Bitmap): ByteArray? = try {
            val out = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                val bytes = out.toByteArray()
                bytes.takeIf { it.isNotEmpty() }
            } else null
        } catch (_: Exception) {
            null
        }

        fun encodeBitmapToBase64Png(bitmap: Bitmap): String? =
            encodeBitmapToPngBytes(bitmap)?.let { Base64.getEncoder().encodeToString(it) }

        fun encodeBytesToBase64(bytes: ByteArray): String =
            Base64.getEncoder().encodeToString(bytes)

        fun decodeBase64ToBytes(base64: String?): ByteArray? {
            if (base64.isNullOrBlank()) return null
            return try {
                Base64.getDecoder().decode(base64.trim())
            } catch (_: Exception) {
                null
            }
        }

        fun decodeBase64Bitmap(base64: String?): Bitmap? {
            val bytes = decodeBase64ToBytes(base64) ?: return null
            return try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Exception) {
                null
            }
        }
    }
}
