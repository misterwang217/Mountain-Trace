package com.example.shanji.dev.data

import java.io.File

sealed interface ActivityDeletionResult {
    data class Deleted(val activityId: String, val cleanupPending: Boolean) : ActivityDeletionResult
    data object ActivityNotFound : ActivityDeletionResult
    data object ActivityChanged : ActivityDeletionResult
    data object ActivityInUse : ActivityDeletionResult
}

/** Database deletion commits first. Unrecognized or changed private files are retained, never adopted. */
internal class ActivityDeletion(private val db: ImportDatabase, private val files: PrivateTrackFiles) {
    private val dao get() = db.imports()
    private data class Cleanup(val path: String, val resolve: () -> File?, val hash: String, val size: Long)

    fun delete(id: String, revision: Long): ActivityDeletionResult {
        var result: ActivityDeletionResult = ActivityDeletionResult.ActivityNotFound
        val cleanup = mutableListOf<Cleanup>()
        var retainedDiagnostics = false
        var recordingMedia: RecordingMedia? = null
        db.runInTransaction {
            val activity = dao.activityOrNull(id) ?: return@runInTransaction
            if (activity.revision != revision) {
                result = ActivityDeletionResult.ActivityChanged
                return@runInTransaction
            }
            val asset = dao.asset(activity.assetId)
            val sessions = dao.deletionSessions(id, asset.id, asset.relativePath)
            if (activity.state != "completed" || dao.pendingAsset(asset.id) != null ||
                dao.pendingContent(asset.contentKey) != null || dao.pending(id) != null ||
                sessions.any { it.state != "completed" || it.activeSlot != null } ||
                sessions.any { it.id == id && (activity.origin != "gps_recording" ||
                    it.id != asset.id || activity.summaryId != it.id || asset.kind != "recorded_final_gpx" ||
                    it.finalAssetId != asset.id || it.finalRelativePath != asset.relativePath ||
                    asset.relativePath != "tracks/recorded/${it.id}.gpx" ||
                    it.journalRelativePath != "sessions/${it.id}/track.journal") }) {
                result = ActivityDeletionResult.ActivityInUse
                return@runInTransaction
            }
            val stored = files.storedFile(asset)
            // Both recognized GPX paths have exactly two directories beneath the private root.
            val root = stored?.parentFile?.parentFile?.parentFile
            if (root != null && activity.origin == "gps_recording" && sessions.any { it.id == id }) {
                recordingMedia = runCatching { RecordingMedia(root, id) }.getOrNull()
            }
            val photoFiles = root?.let { ActivityPhotoFiles(it) }
            val photos = dao.activityPhotos(id)
            photos.forEach { photo ->
                cleanup += Cleanup(photo.relativePath, { photoFiles?.expectedPrivateFile(photo) }, photo.sha256, photo.byteSize)
            }
            dao.deleteActivityPhotos(id)
            dao.deleteActivityReceipts(id)
            check(dao.deleteCompletedActivity(id, revision) == 1)
            // Explicit activity deletion also removes its private reference copy.
            // Independent routes and other activities' snapshots remain untouched.
            db.personalRoutes().deleteSnapshot(id)
            sessions.filter { it.id == id }.forEach { session ->
                check(dao.deleteCompletedSession(session.id, session.revision) == 1)
                // Journals/manifests have no immutable file hash in their row. Keep these private diagnostics.
                retainedDiagnostics = true
            }
            if (dao.summaryReferenceCount(activity.summaryId) == 0) dao.deleteSummary(activity.summaryId)
            if (dao.assetReferenceCount(asset.id) == 0 &&
                dao.deletionSessions(id, asset.id, asset.relativePath).isEmpty()) {
                dao.deleteAssetSummaries(asset.id)
                dao.deleteAsset(asset.id)
                cleanup += Cleanup(asset.relativePath, { files.storedFile(asset) }, asset.sha256, asset.byteSize)
            }
            result = ActivityDeletionResult.Deleted(id, retainedDiagnostics)
        }
        if (result !is ActivityDeletionResult.Deleted) return result
        var pending = retainedDiagnostics
        if (recordingMedia != null && !runCatching { recordingMedia?.deleteSavedItems() == true }.getOrDefault(false)) {
            pending = true
        }
        for (item in cleanup) {
            // Other repositories do not share this object's monitor. Protect re-reference checks and unlink
            // with the database writer transaction, including restore/import/session references.
            val done = runCatching {
                var cleared = false
                db.runInTransaction {
                    if (dao.privatePathReferenceCount(item.path) != 0) {
                        cleared = true // Reused file now belongs to a surviving activity; leave it intact.
                    } else {
                        val file = item.resolve()
                        cleared = file != null && (!file.exists() ||
                            (files.verify(file, item.hash, item.size) && file.delete()))
                    }
                }
                cleared
            }.getOrDefault(false)
            if (!done) pending = true
        }
        return ActivityDeletionResult.Deleted(id, pending)
    }
}
