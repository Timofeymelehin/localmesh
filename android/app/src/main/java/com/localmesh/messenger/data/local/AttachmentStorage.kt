package com.localmesh.messenger.data.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File

data class StoredAttachment(
    val absolutePath: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
)

class AttachmentTooLargeException(sizeBytes: Long, maxBytes: Long) :
    IllegalArgumentException("Файл слишком большой (${sizeBytes / 1024} КБ). Максимум: ${maxBytes / (1024 * 1024)} МБ.")

/**
 * Stores all sent and received attachments strictly inside app-private local storage.
 */
class AttachmentStorage(private val context: Context) {
    private val attachmentsDir: File by lazy {
        File(context.filesDir, "attachments").apply { mkdirs() }
    }

    fun copyFromUri(uri: Uri, messageId: String): StoredAttachment {
        val resolver = context.contentResolver
        val originalMime = resolver.getType(uri) ?: "application/octet-stream"
        val originalName = sanitizeFileName(queryDisplayName(uri) ?: "file")

        val rawBytes = resolver.openInputStream(uri)?.use { input ->
            input.readBytes()
        } ?: throw IllegalStateException("Не удалось прочитать выбранный файл")

        val (finalBytes, finalMime, finalName) = if (
            originalMime.startsWith("image/") && originalMime != "image/gif"
        ) {
            val compressed = compressImageBytes(rawBytes)
            if (compressed != null && compressed.size < rawBytes.size) {
                val baseName = originalName.substringBeforeLast('.')
                Triple(compressed, "image/jpeg", "${baseName.ifBlank { "photo" }}.jpg")
            } else {
                Triple(rawBytes, originalMime, originalName)
            }
        } else {
            Triple(rawBytes, originalMime, originalName)
        }

        if (finalBytes.size.toLong() > MAX_ATTACHMENT_BYTES) {
            throw AttachmentTooLargeException(finalBytes.size.toLong(), MAX_ATTACHMENT_BYTES)
        }

        val target = File(attachmentsDir, "${messageId}_$finalName")
        target.writeBytes(finalBytes)

        return StoredAttachment(
            absolutePath = target.absolutePath,
            displayName = finalName,
            mimeType = finalMime,
            sizeBytes = target.length(),
        )
    }

    private fun compressImageBytes(rawBytes: ByteArray): ByteArray? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return null

            var sampleSize = 1
            while (maxOf(width / sampleSize, height / sampleSize) > MAX_IMAGE_DIMENSION_PX * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null

            val maxDim = maxOf(decoded.width, decoded.height)
            val scaled = if (maxDim > MAX_IMAGE_DIMENSION_PX) {
                val ratio = MAX_IMAGE_DIMENSION_PX.toFloat() / maxDim.toFloat()
                val newW = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val newH = (decoded.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, newW, newH, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            scaled.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    fun saveBytes(messageId: String, fileName: String, mimeType: String, bytes: ByteArray): StoredAttachment {
        val safeName = sanitizeFileName(fileName)
        val target = File(attachmentsDir, "${messageId}_$safeName")
        target.writeBytes(bytes)
        return StoredAttachment(
            absolutePath = target.absolutePath,
            displayName = safeName,
            mimeType = mimeType,
            sizeBytes = bytes.size.toLong(),
        )
    }

    fun readBytes(absolutePath: String): ByteArray = File(absolutePath).readBytes()

    fun getTotalStorageBytes(): Long {
        return attachmentsDir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    private fun queryDisplayName(uri: Uri): String? {
        return context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }

    private fun sanitizeFileName(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._а-яА-ЯёЁ-]"), "_").take(80).ifBlank { "file" }
    }

    companion object {
        const val MAX_ATTACHMENT_BYTES = 5L * 1024L * 1024L // 5 MB
        const val MAX_IMAGE_DIMENSION_PX = 1280
        const val JPEG_QUALITY = 75
    }
}
