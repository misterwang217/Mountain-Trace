package com.example.shanji.dev.data

import com.example.shanji.dev.domain.archive.ArchiveActivitySnapshot
import com.example.shanji.dev.domain.archive.ArchiveReadFile
import com.example.shanji.dev.domain.archive.PersonalArchiveReader
import com.example.shanji.dev.domain.archive.ValidatedPersonalArchive
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.GpxException
import com.example.shanji.dev.domain.track.GpxImporter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Clock
import java.util.UUID
import java.util.concurrent.Callable

class PersonalArchiveRestoreException(
    val reasonCode: String,
    val activityId: String? = null,
    val photoId: String? = null,
    cause: Throwable? = null,
) : IllegalStateException(reasonCode, cause)

enum class ArchiveRouteRestoreOutcome { ADD, EXISTING, ID_CONFLICT, SOURCE_CONFLICT, DUPLICATE_SOURCE }

/** Metadata of a route in the selected archive only; never exposes local rows or GPX payloads. */
data class ArchiveRouteRestoreDecision(
    val id: String,
    val title: String,
    val revision: Long,
    val outcome: ArchiveRouteRestoreOutcome,
)

data class PersonalArchiveRestorePreview internal constructor(
    val restoreId: String,
    val activityCount: Int,
    val activitiesToAdd: Int,
    val existingActivities: Int,
    val conflictingActivities: Int,
    val photosToAdd: Int,
    val reusedTracks: Int,
    val routeCount: Int = 0,
    val routesToAdd: Int = 0,
    val existingRoutes: Int = 0,
    val conflictingRoutes: Int = 0,
    val referenceSnapshotsToAdd: Int = 0,
    val routeDecisions: List<ArchiveRouteRestoreDecision> = emptyList(),
)

data class PersonalArchiveRestoreReport(
    val activitiesAdded: Int,
    val existingActivitiesSkipped: Int,
    val conflictingActivitiesSkipped: Int,
    val photosAdded: Int,
    val tracksReused: Int,
    val temporaryFilesCleaned: Boolean = true,
    val routesAdded: Int = 0,
    val existingRoutesSkipped: Int = 0,
    val conflictingRoutesSkipped: Int = 0,
    val referenceSnapshotsAdded: Int = 0,
)

/**
 * Two-phase, additive restore of a fully validated personal archive. The preview phase writes only
 * private cache staging files. Commit preserves archived activity IDs for idempotency, never
 * overwrites an indexed asset, and inserts all new database rows in one Room transaction.
 */
class PersonalArchiveRestoreRepository(
    private val db: ImportDatabase,
    private val trackFiles: PrivateTrackFiles,
    private val photoFiles: ActivityPhotoFiles,
    private val cacheDirectory: File,
    private val clock: Clock = Clock.systemUTC(),
) {
    companion object {
        private val PHOTO_EXTENSIONS = mapOf("image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp")
        private const val GPX_MIME = "application/gpx+xml"
    }

    private val previews = LinkedHashMap<String, RestoreState>()
    private val cleanupOnlyStates = LinkedHashMap<String, CleanupState>()
    private val dao get() = db.imports()

    /** Caller supplies a URI-backed stream factory. This method consumes and closes the input. */
    @Synchronized
    fun prepareRestore(openInput: () -> InputStream): PersonalArchiveRestorePreview {
        val staging = try { PrivateArchivePayloadStore.create(cacheDirectory) }
            catch (failure: Exception) { throw PersonalArchiveRestoreException("STAGING_UNAVAILABLE", cause = failure) }
        val archive = try {
            openInput().use { PersonalArchiveReader.read(it, staging) }
        } catch (failure: Exception) {
            try { staging.discard() } catch (cleanupFailure: Exception) { failure.addSuppressed(cleanupFailure) }
            throw PersonalArchiveRestoreException(readerFailureCode(failure), cause = failure)
        }
        try {
            val invalidTracks = validateTrackPayloads(archive)
            val plan = db.runInTransaction(Callable { buildPlan(archive, invalidTracks) })
            val id = UUID.randomUUID().toString()
            val preview = PersonalArchiveRestorePreview(id, archive.manifest.activities.size,
                plan.activities.size, plan.existingActivities, plan.conflictingActivities,
                plan.activities.sumOf { it.photos.size }, plan.reusedTracks,
                archive.manifest.routes.size, plan.routes.routesToAdd, plan.routes.existingRoutes,
                plan.routes.conflictingRoutes, plan.routes.referencesToAdd, plan.routes.routeDecisions)
            previews[id] = RestoreState(preview, archive, plan)
            return preview
        } catch (failure: Exception) {
            runCatching { archive.close() }
            if (failure is PersonalArchiveRestoreException) throw failure
            throw PersonalArchiveRestoreException("RESTORE_PREFLIGHT_FAILED", cause = failure)
        }
    }

    /** Call only after the user explicitly confirms the preview. Stale previews must be prepared again. */
    @Synchronized
    fun commitRestore(preview: PersonalArchiveRestorePreview): PersonalArchiveRestoreReport {
        val state = previews[preview.restoreId]
        if (state == null || state.preview != preview) throw PersonalArchiveRestoreException("PREVIEW_NOT_FOUND")
        verifyPlanStillCurrent(state.plan)

        val createdFiles = ArrayList<CreatedFile>()
        try {
            state.plan.newAssets.forEach { asset ->
                val source = state.plan.trackSources.getValue(asset.id)
                val target = trackFiles.storedFile(asset)
                    ?: throw PersonalArchiveRestoreException("UNSUPPORTED_TRACK_PATH")
                publish(target, { state.archive.openStream(source.entryPath) }, source.sha256, source.byteSize)
                createdFiles += CreatedFile(target, source.sha256, source.byteSize, asset.relativePath, asset.id)
            }
            state.plan.activities.forEach { planned ->
                planned.photos.forEach { photo ->
                    val file = state.archive.files.single { it.entryPath == photo.entryPath }
                    val stored = photoFiles.copyAndPublishExclusive(photo.row.id, photo.row.mimeType) {
                        state.archive.openStream(file.entryPath)
                    }
                    val published = photoFiles.expectedPrivateFile(photo.row)
                        ?: throw PersonalArchiveRestoreException("UNSUPPORTED_PHOTO_PATH", planned.row.id, photo.row.id)
                    createdFiles += CreatedFile(published, photo.row.sha256, photo.row.byteSize,
                        photo.row.relativePath, photo.row.id)
                    if (stored.relativePath != photo.row.relativePath || stored.sha256 != photo.row.sha256 ||
                        stored.byteSize != photo.row.byteSize) {
                        throw PersonalArchiveRestoreException("PHOTO_STAGING_MISMATCH", planned.row.id, photo.row.id)
                    }
                }
            }

            db.runInTransaction {
                checkPlanCurrent(state.plan, createdFiles)
                state.plan.newAssets.forEach { dao.insertAsset(it.copy(verifiedAtMs = clock.millis())) }
                state.plan.summariesToInsert.forEach(dao::insertSummary)
                state.plan.activities.forEach { planned ->
                    dao.insertActivity(planned.row)
                    planned.photos.forEach { photo -> dao.insertActivityPhoto(photo.row) }
                }
                state.plan.routes.insert()
            }
            previews.remove(preview.restoreId)
            val cleaned = runCatching { state.archive.close() }.isSuccess
            if (!cleaned) cleanupOnlyStates[preview.restoreId] = CleanupState(preview, state.archive)
            return PersonalArchiveRestoreReport(state.plan.activities.size, state.plan.existingActivities,
                state.plan.conflictingActivities, state.plan.activities.sumOf { it.photos.size }, state.plan.reusedTracks, cleaned,
                state.plan.routes.routesToAdd, state.plan.routes.existingRoutes, state.plan.routes.conflictingRoutes,
                state.plan.routes.referencesToAdd)
        } catch (failure: Exception) {
            cleanupCreated(createdFiles)
            if (failure is PersonalArchiveRestoreException) throw failure
            throw PersonalArchiveRestoreException("RESTORE_COMMIT_FAILED", cause = failure)
        }
    }

    /** Cleans a preview or committed staging; committed activities are never changed. */
    @Synchronized
    fun cancelRestore(preview: PersonalArchiveRestorePreview): Boolean {
        val state = previews[preview.restoreId]?.let { CleanupState(it.preview, it.archive) }
            ?: cleanupOnlyStates[preview.restoreId] ?: return false
        if (state.preview != preview) return false
        // Cancellation revokes commit permission before attempting fallible disk cleanup.
        previews.remove(preview.restoreId)
        cleanupOnlyStates[preview.restoreId] = state
        try { state.archive.close() } catch (_: Exception) { return false }
        cleanupOnlyStates.remove(preview.restoreId)
        return true
    }

    private fun validateTrackPayloads(archive: ValidatedPersonalArchive): Set<String> {
        val invalid = LinkedHashSet<String>()
        for (activity in archive.manifest.activities) {
            val file = archive.files.single { it.activityId == activity.activityId && it.kind == "track" }
            try {
                val parsed = archive.openStream(file.entryPath).use {
                    GpxImporter().parse(it, CoordinateSystem.WGS84, activity.originalName)
                }
                if (parsed.receipt.sourceSha256 != file.sha256 || parsed.receipt.sourceByteSize.toLong() != file.byteSize) {
                    invalid += activity.activityId
                }
            } catch (_: GpxException) {
                invalid += activity.activityId
            } catch (failure: Exception) {
                throw PersonalArchiveRestoreException("RESTORE_TRACK_READ_FAILED", activity.activityId, cause = failure)
            }
        }
        return invalid
    }

    private fun buildPlan(archive: ValidatedPersonalArchive, invalidTracks: Set<String>): RestorePlan {
        val byActivity = archive.files.filter { it.kind in setOf("track", "photo") }.groupBy { it.activityId }
        val plannedAssets = LinkedHashMap<String, AssetDecision>()
        val plannedSummaries = LinkedHashMap<String, SummaryDecision>()
        val plannedPhotoIds = HashSet<String>()
        val additions = ArrayList<ActivityDecision>()
        var existingCount = 0
        var conflictCount = 0

        for (snapshot in archive.manifest.activities) {
            val activityId = snapshot.activityId
            if (dao.activityOrNull(activityId) != null) {
                existingCount++
                continue
            }
            if (dao.receipt(activityId) != null || dao.pending(activityId) != null || db.sessions().session(activityId) != null ||
                db.personalRoutes().snapshot(activityId) != null) {
                conflictCount++
                continue
            }
            val activityFiles = byActivity[activityId].orEmpty()
            val track = activityFiles.singleOrNull { it.kind == "track" }
            val summary = try { SummaryCodec.decode(snapshot.summaryPayloadJson, requireCompleteMetrics = true) } catch (_: Exception) { null }
            if (activityId in invalidTracks || track == null || track.mimeType != GPX_MIME || track.sha256 != snapshot.assetSha256 ||
                track.byteSize != snapshot.assetByteSize || snapshot.coordinateSystem != "WGS84" ||
                snapshot.mediaType != GPX_MIME || summary == null || summary.inputSha256 != snapshot.assetSha256) {
                conflictCount++
                continue
            }

            val contentKey = contentKey(snapshot, track)
            var decision = plannedAssets[contentKey]
            if (decision == null) {
                val existing = dao.assetByContent(contentKey)
                if (existing != null) {
                    if (!isReusableAsset(existing, snapshot, track)) {
                        conflictCount++
                        continue
                    }
                    decision = AssetDecision(existing, insert = false, source = track)
                } else {
                    if (dao.pendingContent(contentKey) != null) {
                        conflictCount++
                        continue
                    }
                    val assetId = chooseAssetId(snapshot, plannedAssets.values.map { it.row.id }.toSet())
                    val relativePath = trackRelativePath(snapshot.assetKind, assetId)
                    val asset = AssetRow(assetId, contentKey, relativePath, track.sha256, track.byteSize,
                        snapshot.originalName, snapshot.createdAtMs, clock.millis(), state = "ready",
                        coordinateSystem = snapshot.coordinateSystem, kind = snapshot.assetKind,
                        mediaType = snapshot.mediaType, sourceKind = snapshot.assetSourceKind)
                    decision = AssetDecision(asset, insert = true, source = track)
                }
                plannedAssets[contentKey] = decision
            }

            val summaryRow = chooseSummary(snapshot, decision.row.id, plannedSummaries)
            val activity = ActivityRow(activityId, decision.row.id, summaryRow.id, snapshot.dateLocal,
                snapshot.dateSource, snapshot.timePrecision, snapshot.timezoneId, snapshot.startedAtMs,
                snapshot.endedAtMs, snapshot.createdAtMs, snapshot.updatedAtMs, snapshot.activityRevision,
                snapshot.title, snapshot.notes, snapshot.archivedAtMs, snapshot.origin, "completed")
            val photos = ArrayList<PhotoDecision>()
            for (photoFile in activityFiles.filter { it.kind == "photo" }) {
                val createdAt = photoFile.createdAtMs
                val extension = PHOTO_EXTENSIONS[photoFile.mimeType]
                if (createdAt == null || extension == null) {
                    photos.clear()
                    break
                }
                val photoId = choosePhotoId(photoFile.id, photoFile.mimeType, plannedPhotoIds)
                plannedPhotoIds += photoId
                photos += PhotoDecision(photoFile.entryPath, ActivityPhotoRow(photoId, activityId,
                    "activity-photos/$photoId.$extension", photoFile.mimeType, photoFile.byteSize,
                    photoFile.sha256, createdAt, caption = photoFile.caption, sortOrder = photoFile.sortOrder))
            }
            if (photos.size != activityFiles.count { it.kind == "photo" }) {
                // Do not import an activity partially if one of its attachments cannot be indexed.
                conflictCount++
                if (decision.insert && additions.none { it.asset.row.id == decision.row.id }) plannedAssets.remove(contentKey)
                continue
            }
            additions += ActivityDecision(activity, decision, summaryRow, photos)
            plannedSummaries[summaryRow.id] = summaryRow
        }
        val assetsToInsert = additions.map { it.asset }.filter { it.insert }.distinctBy { it.row.id }.map { it.row }
        val trackSources = additions.mapNotNull { item ->
            item.asset.source?.takeIf { item.asset.insert }?.let { source -> item.asset.row.id to source }
        }.toMap()
        val reusedTracks = additions.map { it.asset }.filter { !it.insert }.distinctBy { it.row.id }.size
        return RestorePlan(additions, existingCount, conflictCount, reusedTracks, assetsToInsert,
            additions.map { it.summary }.filter { it.insert }.distinctBy { it.id }.map { it.row }, trackSources,
            ArchiveRouteRestorePlan(db, archive, additions.map { it.row.id }.toSet()))
    }

    private fun verifyPlanStillCurrent(plan: RestorePlan) {
        try {
            db.runInTransaction(Callable { checkPlanCurrent(plan) })
        } catch (failure: PersonalArchiveRestoreException) {
            throw failure
        } catch (failure: Exception) {
            throw PersonalArchiveRestoreException("DATABASE_RECHECK_FAILED", cause = failure)
        }
    }

    /** Recheck database identities inside the insertion transaction, including files just published. */
    private fun checkPlanCurrent(plan: RestorePlan, publishedFiles: List<CreatedFile>? = null) {
        plan.routes.checkCurrent()
        plan.activities.forEach { item ->
            val id = item.row.id
            if (dao.activityOrNull(id) != null || dao.receipt(id) != null || dao.pending(id) != null ||
                db.sessions().session(id) != null || db.personalRoutes().snapshot(id) != null)
                throw PersonalArchiveRestoreException("PREVIEW_STALE", id)
        }
        plan.newAssets.forEach { asset ->
            if (dao.assetOrNull(asset.id) != null || dao.assetByContent(asset.contentKey) != null ||
                dao.pendingContent(asset.contentKey) != null || dao.pendingAsset(asset.id) != null ||
                db.sessions().session(asset.id) != null || dao.assetByRelativePath(asset.relativePath) != null) {
                throw PersonalArchiveRestoreException("PREVIEW_STALE")
            }
            val target = trackFiles.storedFile(asset) ?: throw PersonalArchiveRestoreException("UNSUPPORTED_TRACK_PATH")
            if (!expectedRestoreFile(target, asset.sha256, asset.byteSize, publishedFiles)) {
                throw PersonalArchiveRestoreException("PREVIEW_STALE")
            }
        }
        plan.activities.forEach { item ->
            if (!item.asset.insert) {
                val current = dao.assetOrNull(item.asset.row.id)
                if (current != item.asset.row || dao.assetByContent(item.asset.row.contentKey) != current ||
                    !isReusableAsset(current, item.asset.row, item.asset.source)) {
                    throw PersonalArchiveRestoreException("PREVIEW_STALE", item.row.id)
                }
            }
            if (item.summary.insert && dao.summaryOrNull(item.summary.id) != null) {
                throw PersonalArchiveRestoreException("PREVIEW_STALE", item.row.id)
            }
            if (!item.summary.insert && dao.summaryOrNull(item.summary.id) != item.summary.row) {
                throw PersonalArchiveRestoreException("PREVIEW_STALE", item.row.id)
            }
            item.photos.forEach { photo ->
                if (dao.activityPhoto(photo.row.id) != null ||
                    dao.activityPhotoByRelativePath(photo.row.relativePath) != null ||
                    photoFiles.expectedPrivateFile(photo.row)?.let { file ->
                        !expectedRestoreFile(file, photo.row.sha256, photo.row.byteSize, publishedFiles)
                    } != false) {
                    throw PersonalArchiveRestoreException("PREVIEW_STALE", item.row.id, photo.row.id)
                }
            }
        }
    }

    private fun expectedRestoreFile(target: File, expectedSha256: String, byteSize: Long,
        publishedFiles: List<CreatedFile>?): Boolean {
        if (publishedFiles == null) return !target.exists()
        return runCatching {
            publishedFiles.any { item ->
                item.file.canonicalFile == target.canonicalFile && item.sha256 == expectedSha256 && item.byteSize == byteSize
            } && target.isFile && target.length() == byteSize && sha256(target) == expectedSha256
        }.getOrDefault(false)
    }

    private fun isReusableAsset(asset: AssetRow, snapshot: ArchiveActivitySnapshot, track: ArchiveReadFile): Boolean =
        asset.kind == snapshot.assetKind && asset.sourceKind == snapshot.assetSourceKind && asset.state == "ready" &&
            asset.coordinateSystem == snapshot.coordinateSystem && asset.mediaType == snapshot.mediaType &&
            asset.sha256 == track.sha256 && asset.byteSize == track.byteSize &&
            trackFiles.storedFile(asset)?.let { trackFiles.verify(it, track.sha256, track.byteSize) } == true

    private fun isReusableAsset(current: AssetRow?, expected: AssetRow, source: ArchiveReadFile?): Boolean =
        current != null && current == expected && current.state == "ready" && source != null &&
            trackFiles.storedFile(current)?.let { trackFiles.verify(it, source.sha256, source.byteSize) } == true

    private fun chooseAssetId(snapshot: ArchiveActivitySnapshot, plannedIds: Set<String>): String {
        fun available(id: String): Boolean {
            val path = trackRelativePath(snapshot.assetKind, id)
            return id !in plannedIds && dao.assetOrNull(id) == null && dao.assetByRelativePath(path) == null &&
                dao.pendingAsset(id) == null && db.sessions().session(id) == null &&
                !File(trackFilesRootPath(snapshot.assetKind, id)).exists()
        }
        val proposed = snapshot.assetId
        if (available(proposed)) return proposed
        while (true) {
            val id = UUID.randomUUID().toString()
            if (available(id)) return id
        }
    }

    private fun chooseSummary(snapshot: ArchiveActivitySnapshot, assetId: String,
        planned: Map<String, SummaryDecision>): SummaryDecision {
        val plannedSummary = planned[snapshot.summaryId]
        val existing = plannedSummary?.row ?: dao.summaryOrNull(snapshot.summaryId)
        if (existing == null) return SummaryDecision(SummaryRow(snapshot.summaryId, assetId,
            snapshot.summaryPayloadJson, snapshot.summaryComputedAtMs), insert = true)
        if (existing.assetId == assetId && existing.payloadJson == snapshot.summaryPayloadJson &&
            existing.computedAtMs == snapshot.summaryComputedAtMs) {
            return plannedSummary ?: SummaryDecision(existing, insert = false)
        }
        var id: String
        do { id = UUID.randomUUID().toString() } while (id in planned || dao.summaryOrNull(id) != null)
        return SummaryDecision(SummaryRow(id, assetId, snapshot.summaryPayloadJson,
            snapshot.summaryComputedAtMs), insert = true)
    }

    private fun choosePhotoId(proposed: String, mimeType: String, plannedIds: Set<String>): String {
        fun available(id: String): Boolean {
            if (id in plannedIds || dao.activityPhoto(id) != null) return false
            val extension = PHOTO_EXTENSIONS.getValue(mimeType)
            val relativePath = "activity-photos/$id.$extension"
            if (dao.activityPhotoByRelativePath(relativePath) != null) return false
            val row = ActivityPhotoRow(id, "", relativePath, mimeType, 0, "", 0)
            return photoFiles.expectedPrivateFile(row)?.exists() != true
        }
        if (available(proposed)) return proposed
        while (true) {
            val id = UUID.randomUUID().toString()
            if (available(id)) return id
        }
    }

    private fun contentKey(snapshot: ArchiveActivitySnapshot, track: ArchiveReadFile): String =
        if (snapshot.assetKind == "recorded_final_gpx") {
            "personal_local:recorded:${snapshot.assetId}:${track.sha256}:${track.byteSize}"
        } else "personal_local:gpx:${track.sha256}:${track.byteSize}"

    private fun trackRelativePath(kind: String, id: String): String = when (kind) {
        "imported_original_gpx" -> "tracks/imported/$id.gpx"
        "recorded_final_gpx" -> "tracks/recorded/$id.gpx"
        else -> throw PersonalArchiveRestoreException("UNSUPPORTED_TRACK_KIND")
    }

    private fun trackFilesRootPath(kind: String, id: String): String = when (kind) {
        "imported_original_gpx" -> trackFiles.finalFile(id).path
        "recorded_final_gpx" -> File(trackFiles.finalFile(id).parentFile!!.parentFile, "recorded/$id.gpx").path
        else -> File(trackFiles.finalFile(id).parentFile, "unknown/$id").path
    }

    private fun publish(target: File, openInput: () -> InputStream, sha256: String, byteSize: Long) {
        val parent = target.parentFile ?: throw IOException("RESTORE_TARGET_INVALID")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("RESTORE_STORAGE_UNAVAILABLE")
        val part = File(parent, ".restore-${UUID.randomUUID()}.part")
        if (!part.createNewFile()) throw IOException("RESTORE_STAGING_COLLISION")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            openInput().use { input ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        count += read
                        if (count > byteSize) throw IOException("RESTORE_SIZE_MISMATCH")
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            val actual = digest.digest().toLowerHex()
            if (count != byteSize || actual != sha256) throw IOException("RESTORE_HASH_MISMATCH")
            if (target.exists()) throw IOException("RESTORE_TARGET_EXISTS")
            // Default move semantics fail if the destination appeared since preflight; never replace it.
            Files.move(part.toPath(), target.toPath())
        } catch (failure: Exception) {
            part.delete()
            throw failure
        }
    }

    private fun cleanupCreated(files: List<CreatedFile>) {
        files.asReversed().forEach { item ->
            // A concurrent operation may now own this path. Keep its indexed file and retain files
            // conservatively if the ownership check cannot be completed.
            runCatching {
                db.runInTransaction {
                    if (!hasFileReference(item) && item.file.isFile && item.file.length() == item.byteSize &&
                        sha256(item.file) == item.sha256) item.file.delete()
                }
            }
        }
    }

    private fun hasFileReference(item: CreatedFile): Boolean {
        if (dao.assetByRelativePath(item.relativePath) != null ||
            dao.activityPhotoByRelativePath(item.relativePath) != null ||
            dao.pendingAsset(item.ownerId) != null || db.sessions().session(item.ownerId) != null) return true
        return db.openHelper.writableDatabase.query(
            "SELECT 1 FROM active_sessions WHERE finalAssetId=? OR finalRelativePath=? OR workingGpxRelativePath=? LIMIT 1",
            arrayOf(item.ownerId, item.relativePath, item.relativePath),
        ).use { it.moveToFirst() }
    }

    private fun readerFailureCode(failure: Exception): String =
        runCatching { failure.javaClass.getMethod("getReasonCode").invoke(failure) as? String }
            .getOrNull() ?: "ARCHIVE_READ_FAILED"

    private fun sha256(file: File): String = FileInputStream(file).use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) { val read = input.read(buffer); if (read < 0) break; digest.update(buffer, 0, read) }
        digest.digest().toLowerHex()
    }

    private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private data class RestoreState(
        val preview: PersonalArchiveRestorePreview,
        val archive: ValidatedPersonalArchive,
        val plan: RestorePlan,
    )
    private data class CleanupState(val preview: PersonalArchiveRestorePreview, val archive: ValidatedPersonalArchive)
    private data class RestorePlan(
        val activities: List<ActivityDecision>,
        val existingActivities: Int,
        val conflictingActivities: Int,
        val reusedTracks: Int,
        val newAssets: List<AssetRow>,
        val summariesToInsert: List<SummaryRow>,
        val trackSources: Map<String, ArchiveReadFile>,
        val routes: ArchiveRouteRestorePlan,
    )
    private data class AssetDecision(val row: AssetRow, val insert: Boolean, val source: ArchiveReadFile?)
    private data class SummaryDecision(val row: SummaryRow, val insert: Boolean) {
        val id get() = row.id
    }
    private data class PhotoDecision(val entryPath: String, val row: ActivityPhotoRow)
    private data class ActivityDecision(
        val row: ActivityRow,
        val asset: AssetDecision,
        val summary: SummaryDecision,
        val photos: List<PhotoDecision>,
    )
    private data class CreatedFile(val file: File, val sha256: String, val byteSize: Long,
        val relativePath: String, val ownerId: String)
}
