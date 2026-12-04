package com.tailconnector.app.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.os.PersistableBundle
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.tailconnector.app.data.normalizeImageMime
import com.tailconnector.app.data.sha256Hex
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ExtractedImage(
    val mime: String,
    val bytes: ByteArray,
    val sha256: String
)

object ClipboardImageHelper {
    const val EXTRA_FROM_REMOTE = "com.tailconnector.from_remote"
    const val CACHE_SUBDIR = "clipboard_images"
    private const val MAX_CACHED_IMAGES = 10

    fun isFromRemoteClip(description: ClipDescription?): Boolean {
        val extras = description?.extras ?: return false
        return extras.getBoolean(EXTRA_FROM_REMOTE, false)
    }

    fun hasImageUri(context: Context, clip: ClipData): Boolean {
        if (clip.itemCount == 0) return false
        val item = clip.getItemAt(0)
        val uri = item.uri ?: return false
        val desc = clip.description
        if (desc != null) {
            for (i in 0 until desc.mimeTypeCount) {
                if (desc.getMimeType(i).startsWith("image/", ignoreCase = true)) {
                    return true
                }
            }
        }
        val resolvedType = try {
            context.contentResolver.getType(uri)
        } catch (_: Throwable) {
            null
        }
        return resolvedType?.startsWith("image/", ignoreCase = true) == true
    }

    fun readImageFromClip(context: Context, clip: ClipData, maxBytes: Int): ExtractedImage? {
        if (clip.itemCount == 0) return null
        val uri = clip.getItemAt(0).uri ?: return null
        val raw = readUriBounded(context, uri, maxBytes) ?: return null
        if (raw.isEmpty()) return null

        val sniffed = sniffSupportedImageMime(raw)
        if (sniffed != null) {
            return ExtractedImage(
                mime = sniffed,
                bytes = raw,
                sha256 = sha256Hex(raw)
            )
        }

        // Convert unsupported local image formats (e.g. HEIC/BMP) into PNG or JPEG.
        val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
        return try {
            val pngOut = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut)
            val pngBytes = pngOut.toByteArray()
            if (pngBytes.isNotEmpty() && pngBytes.size <= maxBytes) {
                ExtractedImage("image/png", pngBytes, sha256Hex(pngBytes))
            } else {
                val jpgOut = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, jpgOut)
                val jpgBytes = jpgOut.toByteArray()
                if (jpgBytes.isNotEmpty() && jpgBytes.size <= maxBytes) {
                    ExtractedImage("image/jpeg", jpgBytes, sha256Hex(jpgBytes))
                } else {
                    null
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun readUriBounded(context: Context, uri: Uri, maxBytes: Int): ByteArray? {
        val stream = try {
            context.contentResolver.openInputStream(uri)
        } catch (_: Throwable) {
            null
        } ?: return null

        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    return@use null
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    fun sniffSupportedImageMime(bytes: ByteArray): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() &&
            bytes[3] == 'G'.code.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 6) {
            val head6 = String(bytes, 0, 6, Charsets.US_ASCII)
            if (head6 == "GIF87a" || head6 == "GIF89a") {
                return "image/gif"
            }
        }
        if (bytes.size >= 12) {
            val riff = String(bytes, 0, 4, Charsets.US_ASCII)
            val webp = String(bytes, 8, 4, Charsets.US_ASCII)
            if (riff == "RIFF" && webp == "WEBP") {
                return "image/webp"
            }
        }
        return null
    }

    fun mimeToExtension(mime: String): String {
        return when (normalizeImageMime(mime)) {
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> "png"
        }
    }

    fun saveImageToCache(context: Context, bytes: ByteArray, mime: String, sha256: String): File {
        val dir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        val ext = mimeToExtension(mime)
        val target = File(dir, "${sha256.take(16)}.$ext")
        val tmp = File(dir, "${sha256.take(16)}.$ext.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
        target.setLastModified(System.currentTimeMillis())
        pruneCacheDir(dir, keepFile = target)
        return target
    }

    private fun pruneCacheDir(dir: File, keepFile: File) {
        val files = dir.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") } ?: return
        if (files.size <= MAX_CACHED_IMAGES) return
        val sorted = files.sortedByDescending { it.lastModified() }
        for (i in MAX_CACHED_IMAGES until sorted.size) {
            val candidate = sorted[i]
            if (candidate.absolutePath != keepFile.absolutePath) {
                candidate.delete()
            }
        }
    }

    fun writeImageToClipboard(context: Context, file: File, mime: String, fromRemote: Boolean) {
        val normalizedMime = normalizeImageMime(mime) ?: "image/png"
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val description = ClipDescription("TailConnector", arrayOf(normalizedMime)).apply {
            extras = PersistableBundle().apply {
                putBoolean(EXTRA_FROM_REMOTE, fromRemote)
            }
        }
        val clip = ClipData(description, ClipData.Item(uri))
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(clip)
    }

    fun saveCachedImageToGallery(
        context: Context,
        file: File,
        mime: String,
        sha256: String
    ): Uri? {
        if (!file.exists()) return null
        val normalizedMime = normalizeImageMime(mime) ?: "image/png"
        val ext = mimeToExtension(normalizedMime)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val suffix = sha256.take(6).ifEmpty { "img" }
        val displayName = "TailConnector_${stamp}_$suffix.$ext"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, normalizedMime)
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/TailConnector"
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null

        return try {
            val out = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Cannot open MediaStore output stream")
            out.use { output ->
                file.inputStream().use { input ->
                    input.copyTo(output)
                }
            }
            val doneValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            uri
        } catch (_: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            null
        }
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024 -> "${(bytes + 512) / 1024} KB"
            else -> "$bytes B"
        }
    }

    fun formatImageLog(mime: String, bytesLen: Int): String {
        val subtype = (normalizeImageMime(mime) ?: mime)
            .substringAfter('/', "IMG")
            .uppercase(Locale.US)
        return "[Image $subtype ${formatBytes(bytesLen.toLong())}]"
    }
}
