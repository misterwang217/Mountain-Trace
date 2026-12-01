package com.example.shanji.dev.data

import com.example.shanji.dev.FieldTrialConfiguration

import com.example.shanji.dev.domain.track.*
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

class OperationConflictException : Exception("IMPORT_OPERATION_CONFLICT")
enum class CommitBoundary { INTENT_SAVED, FILE_PUBLISHED, ROWS_INSERTED }
data class ImportOutcome(val activityId: String, val duplicate: Boolean)
data class SavedActivity(val activity: ActivityRow, val asset: AssetRow, val summary: TrackSummary)
data class RecoveryReport(val recovered: Int, val pending: Int, val unindexedFiles: Int)

sealed interface SavedTrackLoadResult {
    data class Loaded(val track: Track, val recordedProjection: RecordedTrackProjection? = null,
                      val recoveryDisplayUnavailable: Boolean = false) : SavedTrackLoadResult
    data object ActivityNotFound : SavedTrackLoadResult
    data object ActivityChanged : SavedTrackLoadResult
    data object AssetNotFound : SavedTrackLoadResult
    data object AssetNotReady : SavedTrackLoadResult
    data object TrackFileMissing : SavedTrackLoadResult
    data object TrackFileCorrupt : SavedTrackLoadResult
    data object UnsupportedAsset : SavedTrackLoadResult
    data object InvalidGpx : SavedTrackLoadResult
    data object ReadFailed : SavedTrackLoadResult
}

/** One application-scoped instance serializes writers. All methods run off the main thread. */
class GpxRepository(
    private val db: ImportDatabase,
    private val files: PrivateTrackFiles,
    private val clock: Clock = Clock.systemUTC(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val boundary: (CommitBoundary) -> Unit = {},
) {
    private val dao get() = db.imports()

    @Synchronized
    fun importGpx(operationId: String, openInput: () -> InputStream, originalName: String?,
        sourceCrs: CoordinateSystem, control: WorkControl = WorkControl(), committing: () -> Unit = {},
        detectDuplicateOnly: Boolean = false): ImportOutcome {
        require(UUID.fromString(operationId).toString() == operationId)
        if (sourceCrs != CoordinateSystem.WGS84) throw GpxException(GpxErrorCode.COORDINATE_UNRESOLVED)
        val id = UUID.randomUUID().toString()
        var durableIntent = false
        try {
            val part = openInput().use { files.copy(id, it, control) }
            val parsed = part.inputStream().use { GpxImporter().parse(it, sourceCrs, originalName, control) }
            val key = parsed.receipt.idempotencyKey
            dao.receipt(operationId)?.let {
                if (it.contentKey != key || it.state != "committed") throw OperationConflictException()
                committing()
                return ImportOutcome(it.activityId, true)
            }
            dao.pending(operationId)?.let {
                if (it.contentKey != key) throw OperationConflictException()
                committing()
                return finish(it)
            }
            dao.pendingContent(key)?.let { committing(); finish(it) }
            dao.assetByContent(key)?.let { existing ->
                val previous = checkNotNull(dao.activityForAsset(existing.id))
                // Never silently replace missing/corrupt originals from a duplicate selection.
                verifyAsset(existing)
                control.checkCancelled()
                if (detectDuplicateOnly) return ImportOutcome(previous.id, true)
                committing()
                db.runInTransaction { dao.insertReceipt(ReceiptRow(operationId, key, previous.id, clock.millis())) }
                return ImportOutcome(previous.id, true)
            }
            val summary = TrackAnalyzer().analyze(parsed.track, control = control)
            val now = clock.millis()
            val sourceTimeKnown = summary.metrics.getValue("total_time").status == MetricStatus.KNOWN
            val start = if (sourceTimeKnown) parsed.track.segments.first().points.first().recordedAt else null
            val end = if (sourceTimeKnown) parsed.track.segments.last().points.last().recordedAt else null
            val pending = PendingRow(operationId, id, key, parsed.receipt.sourceSha256,
                parsed.receipt.sourceByteSize.toLong(), parsed.track.originalName?.take(200), SummaryCodec.encode(summary),
                (start ?: Instant.ofEpochMilli(now)).atZone(zone).toLocalDate().toString(),
                if (start == null) "imported_on" else "source_time", if (start == null) "unknown" else "exact",
                if (start == null) null else zone.id, start?.toEpochMilli(), end?.toEpochMilli(), now)
            control.checkCancelled()
            committing() // Cancellation stops here: the remaining protocol must finish or remain recoverable.
            db.runInTransaction { dao.insertPending(pending) }
            durableIntent = true
            boundary(CommitBoundary.INTENT_SAVED)
            return finish(pending)
        } finally {
            if (!durableIntent) files.discardScratch(id)
        }
    }

    /** User-confirmed alternate activity; the verified immutable original and summary are shared. */
    @Synchronized
    fun saveDuplicateAsNew(operationId: String, candidateActivityId: String): ImportOutcome {
        require(UUID.fromString(operationId).toString() == operationId)
        val previous = dao.activityOrNull(candidateActivityId) ?: throw IntegrityException()
        val asset = dao.assetOrNull(previous.assetId) ?: throw IntegrityException()
        dao.receipt(operationId)?.let { receipt ->
            val committed = dao.activityOrNull(receipt.activityId)
            if (receipt.state != "committed_duplicate" || receipt.contentKey != asset.contentKey || receipt.activityId != operationId ||
                committed == null || committed.assetId != asset.id || committed.summaryId != previous.summaryId) {
                throw OperationConflictException()
            }
            return ImportOutcome(receipt.activityId, true)
        }
        if (dao.pending(operationId) != null || dao.activityOrNull(operationId) != null ||
            db.sessions().session(operationId) != null) {
            throw OperationConflictException()
        }
        if (asset.coordinateSystem != "WGS84" || asset.mediaType != "application/gpx+xml" ||
            asset.contentKey != "personal_local:gpx:${asset.sha256}:${asset.byteSize}") throw IntegrityException()
        val original = files.storedFile(asset) ?: throw IntegrityException()
        if (!original.isFile || !files.verify(original, asset.sha256, asset.byteSize)) throw IntegrityException()
        val summaryRow = dao.summaryOrNull(previous.summaryId) ?: throw IntegrityException()
        val summary = try { SummaryCodec.decode(summaryRow.payloadJson) }
            catch (_: Exception) { throw IntegrityException() }
        if (summaryRow.assetId != asset.id || summary.inputSha256 != asset.sha256 ||
            summary.parametersHash != sha256(summary.parametersJson.toByteArray(Charsets.UTF_8))) {
            throw IntegrityException()
        }
        val now = clock.millis()
        val activity = previous.copy(id = operationId, createdAtMs = now, updatedAtMs = now,
            revision = 1, title = null, notes = null, archivedAtMs = null,
            origin = "gpx_import", state = "completed")
        db.runInTransaction {
            dao.insertActivity(activity)
            dao.insertReceipt(ReceiptRow(operationId, asset.contentKey, activity.id, now, "committed_duplicate"))
            boundary(CommitBoundary.ROWS_INSERTED)
        }
        return ImportOutcome(activity.id, false)
    }

    private fun finish(pending: PendingRow): ImportOutcome {
        dao.receipt(pending.operationId)?.let { return ImportOutcome(it.activityId, true) }
        if (pending.contentKey != "personal_local:gpx:${pending.sha256}:${pending.byteSize}" ||
            pending.sha256.length != 64 || pending.byteSize <= 0) throw IntegrityException()
        val summary = try { SummaryCodec.decode(pending.summaryJson) }
            catch (_: Exception) { throw IntegrityException() }
        if (summary.inputSha256 != pending.sha256 ||
            summary.parametersHash != sha256(summary.parametersJson.toByteArray(Charsets.UTF_8))) throw IntegrityException()
        files.publish(pending.assetId, pending.sha256, pending.byteSize)
        boundary(CommitBoundary.FILE_PUBLISHED)
        val asset = AssetRow(pending.assetId, pending.contentKey, files.relativePath(pending.assetId),
            pending.sha256, pending.byteSize, pending.originalName, pending.createdAtMs, clock.millis())
        // Distinct table namespaces allow the durable operation UUID to address the activity and summary.
        val activity = ActivityRow(pending.operationId, asset.id, pending.operationId, pending.dateLocal,
            pending.dateSource, pending.timePrecision, pending.timezoneId, pending.startedAtMs, pending.endedAtMs,
            pending.createdAtMs, pending.createdAtMs)
        db.runInTransaction {
            dao.insertAsset(asset)
            dao.insertSummary(SummaryRow(pending.operationId, asset.id, pending.summaryJson, pending.createdAtMs))
            dao.insertActivity(activity)
            dao.insertReceipt(ReceiptRow(pending.operationId, pending.contentKey, activity.id, pending.createdAtMs))
            boundary(CommitBoundary.ROWS_INSERTED)
            dao.removePending(pending.operationId)
        }
        return ImportOutcome(activity.id, false)
    }

    @Synchronized
    fun recover(): RecoveryReport {
        var recovered = 0
        for (pending in dao.pendingImports()) {
            try { finish(pending); recovered++ } catch (_: Exception) { /* Retain intent and bytes for retry. */ }
        }
        val assets = dao.assets()
        assets.forEach { verifyAsset(it) }
        val pending = dao.pendingImports()
        return RecoveryReport(recovered, pending.size,
            files.unindexedCount((assets.map { it.id } + pending.map { it.assetId }).toSet()))
    }

    private fun verifyAsset(asset: AssetRow) {
        val file = files.storedFile(asset)
        val state = when {
            file == null -> "corrupt"
            !file.isFile -> "missing"
            !files.verify(file, asset.sha256, asset.byteSize) -> "corrupt"
            else -> "ready"
        }
        dao.markAsset(asset.id, state, if (state == "ready") clock.millis() else asset.verifiedAtMs)
    }

    @Synchronized
    fun history(): List<SavedActivity> = dao.activities().map { activity ->
        SavedActivity(activity, dao.asset(activity.assetId), SummaryCodec.decode(dao.summary(activity.summaryId).payloadJson))
    }

    /** Read-only load of the GPX backing a saved activity. Run on an IO thread. */
    @Synchronized
    fun loadTrack(savedActivity: SavedActivity): SavedTrackLoadResult {
        val activity = dao.activityOrNull(savedActivity.activity.id) ?: return SavedTrackLoadResult.ActivityNotFound
        if (activity != savedActivity.activity || activity.assetId != savedActivity.asset.id) {
            return SavedTrackLoadResult.ActivityChanged
        }
        val asset = dao.assetOrNull(activity.assetId) ?: return SavedTrackLoadResult.AssetNotFound
        if (!sameAssetIdentity(asset, savedActivity.asset)) return SavedTrackLoadResult.ActivityChanged
        when (asset.state) {
            "missing" -> return SavedTrackLoadResult.TrackFileMissing
            "corrupt" -> return SavedTrackLoadResult.TrackFileCorrupt
            "ready" -> Unit
            else -> return SavedTrackLoadResult.AssetNotReady
        }
        if (asset.mediaType != "application/gpx+xml" || asset.coordinateSystem != "WGS84") {
            return SavedTrackLoadResult.UnsupportedAsset
        }
        val file = files.storedFile(asset) ?: return SavedTrackLoadResult.UnsupportedAsset
        if (!file.exists() || !file.isFile) return SavedTrackLoadResult.TrackFileMissing
        val verified = try { files.verify(file, asset.sha256, asset.byteSize) }
            catch (_: FileNotFoundException) { return SavedTrackLoadResult.TrackFileMissing }
            catch (_: IOException) { return SavedTrackLoadResult.ReadFailed }
        if (!verified) return SavedTrackLoadResult.TrackFileCorrupt

        val parsed = try {
            file.inputStream().use { GpxImporter().parse(it, CoordinateSystem.WGS84, asset.originalName) }
        } catch (_: FileNotFoundException) {
            return SavedTrackLoadResult.TrackFileMissing
        } catch (_: GpxException) {
            return SavedTrackLoadResult.InvalidGpx
        } catch (_: IOException) {
            return SavedTrackLoadResult.ReadFailed
        }
        if (parsed.receipt.sourceSha256 != asset.sha256 || parsed.receipt.sourceByteSize.toLong() != asset.byteSize) {
            return SavedTrackLoadResult.TrackFileCorrupt
        }
        val latestActivity = dao.activityOrNull(activity.id) ?: return SavedTrackLoadResult.ActivityChanged
        val latestAsset = dao.assetOrNull(asset.id) ?: return SavedTrackLoadResult.ActivityChanged
        if (latestActivity != activity || !sameAssetIdentity(latestAsset, asset)) return SavedTrackLoadResult.ActivityChanged
        when (latestAsset.state) {
            "missing" -> return SavedTrackLoadResult.TrackFileMissing
            "corrupt" -> return SavedTrackLoadResult.TrackFileCorrupt
            "ready" -> Unit
            else -> return SavedTrackLoadResult.AssetNotReady
        }
        val recorded = activity.origin == "gps_recording" && asset.kind == "recorded_final_gpx" &&
            asset.sourceKind == "device_gps"
        val projection = if (recorded) runCatching {
            val row = db.sessions().session(activity.id) ?: return@runCatching null
            if (row.id != asset.id || activity.summaryId != row.id || row.finalAssetId != asset.id ||
                row.finalRelativePath != asset.relativePath) return@runCatching null
            val samples = files.completedRecordingSamples(row, parsed.track) ?: return@runCatching null
            val projected = RecordedTrackProjector.project(samples, confirmSegmentStarts = true,
                fieldTrialMode = FieldTrialConfiguration.mode)
            if (db.sessions().session(row.id) != row || dao.activityOrNull(activity.id) != activity ||
                dao.assetOrNull(asset.id)?.let { sameAssetIdentity(it, asset) } != true) null else projected
        }.getOrNull() else null
        if (dao.activityOrNull(activity.id) != activity) return SavedTrackLoadResult.ActivityChanged
        val afterAsset = dao.assetOrNull(asset.id) ?: return SavedTrackLoadResult.ActivityChanged
        if (!sameAssetIdentity(afterAsset, asset) || afterAsset.state != asset.state) return SavedTrackLoadResult.ActivityChanged
        return SavedTrackLoadResult.Loaded(parsed.track, projection, recorded && projection == null)
    }

    private fun sameAssetIdentity(left: AssetRow, right: AssetRow): Boolean =
        left.id == right.id && left.contentKey == right.contentKey && left.relativePath == right.relativePath &&
            left.sha256 == right.sha256 && left.byteSize == right.byteSize && left.originalName == right.originalName &&
            left.coordinateSystem == right.coordinateSystem && left.kind == right.kind &&
            left.mediaType == right.mediaType && left.sourceKind == right.sourceKind

    /** User-confirmed deletion, protected by the revision displayed in the confirmation. */
    @Synchronized
    fun deleteActivity(activityId: String, expectedRevision: Long): ActivityDeletionResult =
        ActivityDeletion(db, files).delete(activityId, expectedRevision)

    @Synchronized
    fun saveNotes(activityId: String, revision: Long, notes: String): Boolean =
        saveNotesWithReceipt(activityId, revision, notes) != null

    /** The returned row belongs to the successful edit transaction, independent of history refresh. */
    @Synchronized
    internal fun saveNotesWithReceipt(activityId: String, revision: Long, notes: String): ActivityRow? {
        require(notes.length <= 2000)
        val stored = notes.takeUnless { it.isBlank() }
        var receipt: ActivityRow? = null
        db.runInTransaction {
            if (dao.updateNotes(activityId, revision, stored, clock.millis()) == 1) {
                receipt = checkNotNull(dao.activityOrNull(activityId))
            }
        }
        return receipt
    }

    @Synchronized
    fun saveTitle(activityId: String, revision: Long, title: String): Boolean =
        saveTitleWithReceipt(activityId, revision, title) != null

    @Synchronized
    internal fun saveTitleWithReceipt(activityId: String, revision: Long, title: String): ActivityRow? {
        require(title.length <= 120)
        val stored = title.trim().takeUnless { it.isEmpty() }
        var receipt: ActivityRow? = null
        db.runInTransaction {
            if (dao.updateTitle(activityId, revision, stored, clock.millis()) == 1) {
                receipt = checkNotNull(dao.activityOrNull(activityId))
            }
        }
        return receipt
    }
}
