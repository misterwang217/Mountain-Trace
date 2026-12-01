package com.example.shanji.dev.data

import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

class PhotoAttachmentException(val reasonCode: String) : java.io.IOException(reasonCode)

data class StoredActivityPhotoFile(
    val relativePath: String,
    val mimeType: String,
    val byteSize: Long,
    val sha256: String,
)

/** Stores user-confirmed photos in app-private files; it never retains the source URI. */
class ActivityPhotoFiles(
    private val root: File,
    private val syncDirectory: (File) -> Unit = { directory ->
        val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    },
) {
    companion object {
        const val MAX_FILE_BYTES = 20 * 1024 * 1024
        private val EXTENSIONS = mapOf("image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp")
    }

    private val directory = File(root, "activity-photos")

    fun copyAndPublish(photoId: String, mimeType: String, openInput: () -> InputStream): StoredActivityPhotoFile =
        copyAndPublishExclusive(photoId, mimeType, openInput)

    /** The final move must fail if any file already occupies the destination; failed publication is rolled back. */
    internal fun copyAndPublishExclusive(
        photoId: String,
        mimeType: String,
        openInput: () -> InputStream,
    ): StoredActivityPhotoFile {
        require(UUID.fromString(photoId).toString() == photoId)
        val normalizedMime = mimeType.lowercase()
        val extension = EXTENSIONS[normalizedMime] ?: throw PhotoAttachmentException("UNSUPPORTED_MIME_TYPE")
        ensureDirectory()
        val part = partFile(photoId)
        check(part.createNewFile()) { "PHOTO_STAGING_ALREADY_EXISTS" }
        var published: File? = null
        var publishedSha256: String? = null
        var publishedByteSize = 0L
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val header = ByteArrayOutputStream(12)
            var total = 0L
            openInput().use { input ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        if (total > MAX_FILE_BYTES) throw PhotoAttachmentException("PHOTO_TOO_LARGE")
                        if (header.size() < 12) header.write(buffer, 0, minOf(count, 12 - header.size()))
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            if (!matchesSignature(normalizedMime, header.toByteArray())) {
                throw PhotoAttachmentException("PHOTO_CONTENT_MIME_MISMATCH")
            }
            syncDirectory(directory)
            val relativePath = relativePath(photoId, normalizedMime)
            val destination = File(root, relativePath)
            val sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            // No REPLACE_EXISTING or ATOMIC_MOVE: this must not replace a file created after preflight.
            Files.move(part.toPath(), destination.toPath())
            published = destination
            publishedSha256 = sha256
            publishedByteSize = total
            syncDirectory(directory)
            return StoredActivityPhotoFile(relativePath, normalizedMime, total, sha256)
        } catch (failure: Exception) {
            // part belongs exclusively to this operation; a pre-existing or raced destination is untouched.
            part.delete()
            published?.let { file ->
                if (file.isFile && file.length() == publishedByteSize &&
                    runCatching { sha256(file) == publishedSha256 }.getOrDefault(false)) file.delete()
            }
            throw failure
        }
    }

    fun resolveVerified(photo: ActivityPhotoRow): File? {
        val file = expectedPrivateFile(photo) ?: return null
        if (!file.isFile || file.length() != photo.byteSize) return null
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        return file.takeIf { actual == photo.sha256 && it.length() == photo.byteSize }
    }

    /** Resolve only the exact UUID/MIME-derived private path; callers still verify the contents. */
    internal fun expectedPrivateFile(photo: ActivityPhotoRow): File? {
        if (runCatching { UUID.fromString(photo.id).toString() }.getOrNull() != photo.id) return null
        val expected = runCatching { relativePath(photo.id, photo.mimeType) }.getOrNull() ?: return null
        if (photo.relativePath != expected) return null
        val file = File(root, expected)
        val canonicalPath = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return null
        val expectedPath = runCatching { root.canonicalFile.toPath().resolve(expected).normalize() }.getOrNull() ?: return null
        return file.takeIf { canonicalPath == expectedPath }
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs()) throw java.io.IOException("PHOTO_STORAGE_UNAVAILABLE")
        if (root.isDirectory) syncDirectory(root)
        syncDirectory(directory)
    }

    private fun partFile(id: String) = File(directory, "$id.photo.part")

    private fun relativePath(id: String, mimeType: String): String {
        val extension = EXTENSIONS[mimeType] ?: throw IllegalArgumentException("UNSUPPORTED_MIME_TYPE")
        return "activity-photos/$id.$extension"
    }

    private fun matchesSignature(mimeType: String, bytes: ByteArray): Boolean = when (mimeType) {
        "image/jpeg" -> bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
        "image/png" -> bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
        "image/webp" -> bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
        else -> false
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
