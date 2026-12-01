package com.example.shanji.dev.data

import java.io.File
import java.io.InputStream
import java.time.Clock
import java.util.UUID

/** All methods that copy, hash, or resolve photo files must run off the main thread. */
class ActivityPhotoRepository(
    private val db: ImportDatabase,
    private val files: ActivityPhotoFiles,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val dao get() = db.imports()

    @Synchronized
    fun attachPhoto(activityId: String, mimeType: String, openInput: () -> InputStream): ActivityPhotoRow {
        return attach(activityId, mimeType, asCover = false, openInput)
    }

    /** The first photo is the cover. Existing photos keep their original files and relative order. */
    @Synchronized
    fun attachCoverPhoto(activityId: String, mimeType: String, openInput: () -> InputStream): ActivityPhotoRow {
        return attach(activityId, mimeType, asCover = true, openInput)
    }

    private fun attach(activityId: String, mimeType: String, asCover: Boolean, openInput: () -> InputStream): ActivityPhotoRow {
        require(UUID.fromString(activityId).toString() == activityId)
        if (dao.activityOrNull(activityId) == null) throw PhotoAttachmentException("ACTIVITY_NOT_FOUND")
        val id = UUID.randomUUID().toString()
        val stored = files.copyAndPublish(id, mimeType, openInput)
        val row = ActivityPhotoRow(id, activityId, stored.relativePath, stored.mimeType,
            stored.byteSize, stored.sha256, clock.millis(), sortOrder = 0L)
        try {
            return db.runInTransaction(java.util.concurrent.Callable {
                if (dao.activityOrNull(activityId) == null) throw PhotoAttachmentException("ACTIVITY_NOT_FOUND")
                val existing = dao.activityPhotos(activityId)
                val inserted = if (asCover) {
                    existing.forEachIndexed { index, photo ->
                        val order = index.toLong() + 1
                        if (photo.sortOrder != order) check(dao.updatePhotoOrder(activityId, photo.id, order) == 1)
                    }
                    row
                } else {
                    row.copy(sortOrder = Math.addExact(existing.maxOfOrNull { it.sortOrder } ?: 0L, 1L))
                }
                dao.insertActivityPhoto(inserted)
                inserted
            })
        } catch (failure: Exception) {
            // Delete only this publication, with no committed index and still matching its bytes.
            // If the database result cannot be confirmed, retain the file rather than risk data loss.
            runCatching {
                if (dao.activityPhoto(row.id) == null && dao.activityPhotoByRelativePath(row.relativePath) == null) {
                    files.resolveVerified(row)?.let { check(it.delete()) { "PHOTO_ROLLBACK_FAILED" } }
                }
            }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    @Synchronized
    fun photosForActivity(activityId: String): List<ActivityPhotoRow> = dao.activityPhotos(activityId)

    /** Independent metadata CAS; photo bytes and activity title/notes revisions are untouched. */
    @Synchronized
    fun savePhotoCaption(activityId: String, photoId: String, expectedCaption: String?, caption: String?): Boolean {
        require(caption == null || caption.length <= 500) { "PHOTO_CAPTION_TOO_LONG" }
        val normalized = caption?.takeUnless { it.isBlank() }
        return dao.updatePhotoCaption(activityId, photoId, expectedCaption, normalized) == 1
    }

    /** The complete displayed order is the CAS token; stale or cross-activity lists cannot partially apply. */
    @Synchronized
    fun reorderPhotos(activityId: String, expectedOrder: List<String>, newOrder: List<String>): Boolean {
        if (expectedOrder.isEmpty() || expectedOrder.size != expectedOrder.toSet().size ||
            newOrder.size != expectedOrder.size || newOrder.toSet() != expectedOrder.toSet()) return false
        var updated = false
        db.runInTransaction {
            if (dao.activityOrNull(activityId) != null &&
                dao.activityPhotos(activityId).map { it.id } == expectedOrder) {
                newOrder.forEachIndexed { index, id ->
                    check(dao.updatePhotoOrder(activityId, id, index.toLong()) == 1)
                }
                updated = true
            }
        }
        return updated
    }

    /** Full metadata CAS: deleting a displayed photo never changes its activity or remaining order. */
    @Synchronized
    fun deletePhoto(activityId: String, expected: ActivityPhotoRow): PhotoDeletionResult {
        var result: PhotoDeletionResult = PhotoDeletionResult.PhotoNotFound
        db.runInTransaction {
            if (dao.activityOrNull(activityId) == null) {
                result = PhotoDeletionResult.ActivityNotFound
                return@runInTransaction
            }
            val current = dao.activityPhoto(expected.id) ?: return@runInTransaction
            if (expected.activityId != activityId || current.activityId != activityId) return@runInTransaction
            if (current != expected) {
                result = PhotoDeletionResult.PhotoChanged
                return@runInTransaction
            }
            check(dao.deleteActivityPhoto(activityId, current.id) == 1)
            result = PhotoDeletionResult.Deleted(current.id, cleanupPending = false)
        }
        if (result !is PhotoDeletionResult.Deleted) return result
        // Commit the index first. Protect re-reference check and unlink from other database writers.
        val cleared = runCatching {
            var done = false
            db.runInTransaction {
                if (dao.privatePathReferenceCount(expected.relativePath) != 0) {
                    done = true // A surviving index owns it; retain the shared file.
                } else {
                    val privateFile = files.expectedPrivateFile(expected)
                    done = privateFile != null && (!privateFile.exists() ||
                        (files.resolveVerified(expected) != null && privateFile.delete()))
                }
            }
            done
        }.getOrDefault(false)
        return PhotoDeletionResult.Deleted(expected.id, cleanupPending = !cleared)
    }

    /** Returns only an indexed, path-validated, size- and hash-verified private file. */
    @Synchronized
    fun verifiedPhotoFile(photoId: String): File? = dao.activityPhoto(photoId)?.let(files::resolveVerified)
}
