package com.localmesh.messenger.data.local

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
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
        val mimeType = resolver.getType(uri) ?: "application/octet-stream"
        val displayName = sanitizeFileName(queryDisplayName(uri) ?: "file")
        val target = File(attachmentsDir, "${messageId}_$displayName")

        resolver.openInputStream(uri)?.use { input ->
            val bytes = input.readBytes()
            if (bytes.size.toLong() > MAX_ATTACHMENT_BYTES) {
                throw AttachmentTooLargeException(bytes.size.toLong(), MAX_ATTACHMENT_BYTES)
            }
            target.writeBytes(bytes)
        } ?: throw IllegalStateException("Не удалось прочитать выбранный файл")

        return StoredAttachment(
            absolutePath = target.absolutePath,
            displayName = displayName,
            mimeType = mimeType,
            sizeBytes = target.length(),
        )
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
    }
}
