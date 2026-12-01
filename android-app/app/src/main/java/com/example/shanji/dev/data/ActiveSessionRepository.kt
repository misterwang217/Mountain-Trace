package com.example.shanji.dev.data

import android.system.Os
import android.system.OsConstants
import com.example.shanji.dev.domain.track.*
import java.io.File
import java.io.FileNotFoundException
import java.io.FileInputStream
import java.security.MessageDigest
import java.time.Clock
import java.util.Collections
import java.util.UUID

class ActiveSessionConflictException : IllegalStateException("ACTIVE_SESSION_CONFLICT")
class CheckpointConflictException : IllegalStateException("SESSION_CHECKPOINT_CONFLICT")
class JournalNeedsRecoveryException : IllegalStateException("SESSION_JOURNAL_NEEDS_RECOVERY")

enum class SessionRecoveryStatus { READY, JOURNAL_AHEAD, DATABASE_AHEAD, DAMAGED_TAIL, JOURNAL_MISSING, HEADER_UNSUPPORTED }
data class SessionRecovery(val status: SessionRecoveryStatus, val session: ActiveSessionRow,
    val durableEntries: List<JournalEntry>, val journalTail: JournalTail?)
data class SessionRepairOutcome(val recovery: SessionRecovery, val repair: JournalRepairResult?)

data class ConfirmedProgressSnapshot(
    val sessionId: String,
    val sessionRevision: Long,
    val durableSequence: Long,
    val durablePointCount: Long,
    val currentSegmentNo: Int,
    val samples: List<RecordedSample>,
    val journalTail: JournalTail,
)

sealed interface ConfirmedProgressSnapshotResult {
    data class Available(val snapshot: ConfirmedProgressSnapshot) : ConfirmedProgressSnapshotResult
    data class Unavailable(val reasonCode: String) : ConfirmedProgressSnapshotResult
}

enum class RecoveryInspectionStatus {
    READY, ZERO_POINT, TAIL_REPAIRABLE, DB_AHEAD, MISSING, CORRUPT,
    FINALIZATION_PENDING, IDENTITY_CONFLICT, NO_ACTIVE_SESSION, ORPHAN_JOURNAL,
    ALREADY_COMPLETED, ALREADY_ABANDONED_EMPTY, BUSY, CHANGED,
}
enum class RecoveryAction { RESUME, FINISH, ABANDON_EMPTY, REPAIR_TAIL }

data class RepairSessionRequest(
    val sessionId: String,
    val expectedRevision: Long,
    val expectedJournalSizeBytes: Long,
    val expectedJournalSha256: String,
)
class SessionRepairRejectedException(val reasonCode: String) : IllegalStateException(reasonCode)

data class AbandonEmptySessionRequest(
    val sessionId: String,
    val expectedRevision: Long,
    val expectedJournalSizeBytes: Long,
    val expectedJournalSha256: String,
)
class EmptySessionAbandonmentRejectedException(val reasonCode: String) : IllegalStateException(reasonCode)

/**
 * Issued by the recording service only after it has stopped accepting locations, removed updates,
 * and drained its single writer. The token is a caller assertion, not a replacement for that barrier.
 */
data class WriterQuiescenceProof internal constructor(val sessionId: String, val expectedRevision: Long?)

data class RecoveryInspection(
    val sessionId: String,
    val inspectedRevision: Long?,
    val rowState: String?,
    val activeSlot: String?,
    val durableSequence: Long?,
    val durablePointCount: Long?,
    val currentSegmentNo: Int?,
    val journalFormatVersion: String?,
    val journalTail: JournalTail?,
    val validEntryCount: Int?,
    val observedLastSequence: Long?,
    val confirmedPrefixMatches: Boolean?,
    val unconfirmedEntryCount: Int,
    val journalSizeBytes: Long?,
    val journalSha256: String?,
    val status: RecoveryInspectionStatus,
    val allowedActions: Set<RecoveryAction>,
    val reasonCode: String?,
    val startedAtMs: Long? = null,
    val lastCheckpointAtMs: Long? = null,
)

/** Does not start a location provider; the future foreground service owns permission and sampling policy. */
class ActiveSessionRepository(
    private val db: ImportDatabase,
    private val root: File,
    private val clock: Clock = Clock.systemUTC(),
    private val syncDirectory: (File) -> Unit = { directory ->
        val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    },
) {
    private val dao = db.sessions()

    @Synchronized fun start(sessionId: String, routeId: String? = null, routeRevision: Long? = null): ActiveSessionRow {
        require(runCatching { UUID.fromString(sessionId).toString() }.getOrNull() == sessionId)
        dao.session(sessionId)?.let { return it } // Same operation ID: idempotent.
        if (dao.active() != null) throw ActiveSessionConflictException()
        if (File(root, "sessions/$sessionId/track.journal").exists()) throw ActiveSessionConflictException()
        SessionJournal(root, sessionId, syncDirectory = syncDirectory) // Header synced before row insertion.
        val now = clock.millis()
        val row = ActiveSessionRow(sessionId, "primary", "starting", "sessions/$sessionId/track.journal",
            null, null, null, now, now, null, 0, 0, 0, SESSION_JOURNAL_VERSION,
            null, null, now, now, 1)
        // A racing insert can fail at the unique index and leave a named orphan; do not delete it here.
        // Preserve the actual database error for diagnostics rather than misclassifying storage failure.
        db.runInTransaction {
            dao.insert(row)
            PersonalRouteRepository(db, clock).captureInTransaction(sessionId, routeId, routeRevision)
        }
        return row
    }

    @Synchronized fun beginRecording(sessionId: String, revision: Long): ActiveSessionRow =
        transition(sessionId, revision, "starting", "recording", incrementSegment = false)

    @Synchronized fun pause(sessionId: String, revision: Long): ActiveSessionRow =
        transition(sessionId, revision, "recording", "paused", incrementSegment = false)

    @Synchronized fun resume(sessionId: String, revision: Long): ActiveSessionRow {
        val row = requireSession(sessionId)
        if (row.state !in setOf("paused", "recoverable")) throw ActiveSessionConflictException()
        return transition(sessionId, revision, row.state, "recording", incrementSegment = true)
    }

    /** A synced journal frame may be ahead of Room after a crash; Room must never lead the file. */
    @Synchronized fun appendCheckpoint(sessionId: String, revision: Long, sample: RecordedSample,
        policy: SampleQualityPolicy): SampleDecision {
        val row = requireSession(sessionId)
        if (row.revision != revision || row.state != "recording" || row.activeSlot != "primary") {
            throw CheckpointConflictException()
        }
        if (sample.segmentIndex != row.currentSegmentNo) throw CheckpointConflictException()
        val journal = SessionJournal(root, sessionId, createIfMissing = false)
        val found = journal.read()
        if (found.tail != JournalTail.CLEAN) throw JournalNeedsRecoveryException()
        if (found.entries.size.toLong() != row.durablePointCount ||
            (found.entries.lastOrNull()?.sample?.sequence ?: 0) != row.durableSequence) throw CheckpointConflictException()
        val decision = journal.append(sample, policy)
        if (decision.status != SampleDecisionStatus.ACCEPTED) return decision
        if (dao.checkpoint(sessionId, sample.sequence, sample.segmentIndex, clock.millis(), revision) != 1) {
            // The synced frame remains an uncommitted tail; recovery must decide before another append.
            throw CheckpointConflictException()
        }
        return decision
    }

    /**
     * Reads only the exact Room-confirmed journal prefix. Call on an IO dispatcher, normally after
     * the recording service broadcasts a changed checkpoint. It never repairs or writes either store.
     */
    @Synchronized fun readConfirmedProgressSnapshot(
        sessionId: String,
        expectedDurableSequence: Long,
        expectedDurablePointCount: Long,
    ): ConfirmedProgressSnapshotResult {
        return try {
        if (!isCanonicalSessionId(sessionId)) return ConfirmedProgressSnapshotResult.Unavailable("INVALID_SESSION_ID")
        if (expectedDurableSequence < 0L || expectedDurablePointCount < 0L ||
            expectedDurablePointCount > 250_000L ||
            (expectedDurablePointCount == 0L) != (expectedDurableSequence == 0L)) {
            return ConfirmedProgressSnapshotResult.Unavailable("INVALID_CHECKPOINT")
        }
        run snapshot@ {
            val rowBefore = dao.session(sessionId)
                ?: return@snapshot ConfirmedProgressSnapshotResult.Unavailable("SESSION_NOT_FOUND")
            if (rowBefore.state !in setOf("starting", "recording", "paused", "recoverable") ||
                rowBefore.activeSlot != "primary") {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("SESSION_NOT_PREVIEWABLE")
            }
            if (rowBefore.durableSequence != expectedDurableSequence ||
                rowBefore.durablePointCount != expectedDurablePointCount) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("CHECKPOINT_MISMATCH")
            }
            if (rowBefore.journalRelativePath != "sessions/$sessionId/track.journal" ||
                rowBefore.journalFormatVersion != SESSION_JOURNAL_VERSION || rowBefore.currentSegmentNo < 0) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_REFERENCE_MISMATCH")
            }
            val journalFile = File(root, rowBefore.journalRelativePath)
            val canonicalFile = runCatching { journalFile.canonicalFile.toPath() }.getOrNull()
                ?: return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_PATH_INVALID")
            val expectedFile = runCatching {
                root.canonicalFile.toPath().resolve(rowBefore.journalRelativePath).normalize()
            }.getOrNull()
            if (expectedFile == null || canonicalFile != expectedFile) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_PATH_INVALID")
            }
            val fileBefore = runCatching { fileStamp(journalFile) }.getOrElse {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_READ_FAILED")
            }
            if (!fileBefore.exists) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_MISSING")
            }
            val scan = try {
                SessionJournal(root, sessionId, createIfMissing = false).loadedSnapshot()
            } catch (_: JournalFormatException) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_HEADER_UNSUPPORTED")
            } catch (_: FileNotFoundException) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_MISSING")
            } catch (_: Exception) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_READ_FAILED")
            }
            if (scan.tail != JournalTail.CLEAN) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_TAIL_NOT_CLEAN")
            }
            val samples = scan.entries.map { it.sample }
            val lastSequence = samples.lastOrNull()?.sequence ?: 0L
            if (scan.entries.size.toLong() != rowBefore.durablePointCount ||
                lastSequence != rowBefore.durableSequence ||
                samples.any { it.sessionId != sessionId || it.segmentIndex > rowBefore.currentSegmentNo }) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("CHECKPOINT_CONTENT_MISMATCH")
            }
            val fileAfter = runCatching { fileStamp(journalFile) }.getOrElse {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_READ_FAILED")
            }
            if (fileAfter != fileBefore) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_CHANGED")
            }
            val rowAfter = dao.session(sessionId)
            if (rowAfter != rowBefore) {
                return@snapshot ConfirmedProgressSnapshotResult.Unavailable("SESSION_CHANGED")
            }
            ConfirmedProgressSnapshotResult.Available(ConfirmedProgressSnapshot(
                sessionId = sessionId,
                sessionRevision = rowBefore.revision,
                durableSequence = rowBefore.durableSequence,
                durablePointCount = rowBefore.durablePointCount,
                currentSegmentNo = rowBefore.currentSegmentNo,
                samples = Collections.unmodifiableList(ArrayList(samples)),
                journalTail = scan.tail,
            ))
        }
        } catch (_: Exception) {
            ConfirmedProgressSnapshotResult.Unavailable("PROGRESS_SNAPSHOT_UNAVAILABLE")
        }
    }

    @Synchronized fun recover(sessionId: String): SessionRecovery {
        val row = requireSession(sessionId)
        val found = try { SessionJournal(root, sessionId, createIfMissing = false).read() }
            catch (_: FileNotFoundException) {
                return SessionRecovery(SessionRecoveryStatus.JOURNAL_MISSING, row, emptyList(), null)
            } catch (_: JournalFormatException) {
                return SessionRecovery(SessionRecoveryStatus.HEADER_UNSUPPORTED, row, emptyList(), null)
            }
        val durable = found.entries.takeWhile { it.sample.sequence <= row.durableSequence }
        if (durable.size.toLong() != row.durablePointCount ||
            (durable.lastOrNull()?.sample?.sequence ?: 0) != row.durableSequence) {
            return SessionRecovery(SessionRecoveryStatus.DATABASE_AHEAD, row, durable, found.tail)
        }
        if (found.tail != JournalTail.CLEAN) {
            return SessionRecovery(SessionRecoveryStatus.DAMAGED_TAIL, row, durable, found.tail)
        }
        if (found.entries.size > durable.size) {
            return SessionRecovery(SessionRecoveryStatus.JOURNAL_AHEAD, row, durable, found.tail)
        }
        val updated = if (row.state in setOf("starting", "recording", "paused")) {
            val changed = dao.transition(row.id, row.state, "recoverable", row.currentSegmentNo,
                "process_restart", clock.millis(), row.revision)
            if (changed != 1) throw CheckpointConflictException()
            requireSession(sessionId)
        } else row
        return SessionRecovery(SessionRecoveryStatus.READY, updated, durable, found.tail)
    }

    /**
     * Inspect a stopped session without changing Room or journal bytes. The caller must provide a
     * service-issued quiescence proof; without it this method returns BUSY. The caller must not
     * mint a proof while sampling or a writer task may still be active.
     */
    @Synchronized fun inspectRecovery(
        sessionId: String,
        writerQuiescenceProof: WriterQuiescenceProof?,
    ): RecoveryInspection {
        if (!isCanonicalSessionId(sessionId)) {
            return emptyInspection(sessionId, RecoveryInspectionStatus.CORRUPT, "INVALID_SESSION_ID")
        }
        if (writerQuiescenceProof == null || writerQuiescenceProof.sessionId != sessionId) {
            return emptyInspection(sessionId, RecoveryInspectionStatus.BUSY, "WRITER_QUIESCENCE_REQUIRED")
        }

        val rowBefore = dao.session(sessionId)
        if (writerQuiescenceProof.expectedRevision != rowBefore?.revision) {
            return inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.CHANGED,
                "STALE_QUIESCENCE_PROOF")
        }
        val journalFile = File(root, "sessions/$sessionId/track.journal")
        val fingerprintBefore = runCatching { fingerprint(journalFile) }.getOrElse {
            return inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.CORRUPT, "JOURNAL_READ_FAILED")
        }

        val imports = db.imports()
        val existingActivity = imports.activityOrNull(sessionId)
        val existingAsset = imports.assetOrNull(sessionId)
        val existingSummary = imports.summaryOrNull(sessionId)
        val inspection = when {
            rowBefore == null && (existingActivity != null || existingAsset != null || existingSummary != null) ->
                emptyInspection(sessionId, RecoveryInspectionStatus.IDENTITY_CONFLICT,
                    "SESSION_ID_ALREADY_USED_BY_ACTIVITY_ASSET_OR_SUMMARY", fingerprintBefore)
            rowBefore == null -> {
                if (fingerprintBefore.exists) emptyInspection(sessionId, RecoveryInspectionStatus.ORPHAN_JOURNAL,
                    "JOURNAL_WITHOUT_SESSION_ROW", fingerprintBefore)
                else emptyInspection(sessionId, RecoveryInspectionStatus.NO_ACTIVE_SESSION,
                    "SESSION_ROW_NOT_FOUND", fingerprintBefore)
            }
            rowBefore.state == "completed" -> {
                if (isMatchingCompletedIdentity(rowBefore, existingActivity, existingAsset, existingSummary)) {
                    inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.ALREADY_COMPLETED,
                        "SESSION_ALREADY_COMPLETED", fingerprintBefore)
                } else inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.IDENTITY_CONFLICT,
                    "COMPLETED_SESSION_REFERENCES_MISMATCH", fingerprintBefore)
            }
            existingActivity != null || existingAsset != null || existingSummary != null ->
                inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.IDENTITY_CONFLICT,
                    "SESSION_ID_ALREADY_USED_BY_ACTIVITY_ASSET_OR_SUMMARY", fingerprintBefore)
            rowBefore.state == "abandoned_empty" && rowBefore.activeSlot == null ->
                inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY,
                    "USER_ABANDONED_EMPTY", fingerprintBefore)
            rowBefore.activeSlot != "primary" ->
                inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.NO_ACTIVE_SESSION,
                    "SESSION_DOES_NOT_OWN_PRIMARY_SLOT", fingerprintBefore)
            rowBefore.state == "finalizing" -> {
                val validIntent = rowBefore.finalAssetId == sessionId &&
                    rowBefore.finalRelativePath == "tracks/recorded/$sessionId.gpx" &&
                    rowBefore.journalRelativePath == "sessions/$sessionId/track.journal" &&
                    rowBefore.journalFormatVersion == SESSION_JOURNAL_VERSION &&
                    rowBefore.durablePointCount in 1..250_000L && rowBefore.durableSequence > 0L
                if (!validIntent) inspectionForRow(sessionId, rowBefore,
                    RecoveryInspectionStatus.IDENTITY_CONFLICT, "FINALIZATION_INTENT_MISMATCH", fingerprintBefore)
                else inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.FINALIZATION_PENDING,
                    "FINALIZATION_REQUIRES_EXPLICIT_RETRY", fingerprintBefore).copy(
                    allowedActions = setOf(RecoveryAction.FINISH),
                    journalSizeBytes = if (fingerprintBefore.exists) fingerprintBefore.sizeBytes else 0L,
                )
            }
            rowBefore.state !in setOf("starting", "recording", "paused", "recoverable") ->
                inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.CORRUPT,
                    "UNKNOWN_SESSION_STATE", fingerprintBefore)
            rowBefore.journalRelativePath != "sessions/$sessionId/track.journal" ||
                rowBefore.journalFormatVersion != SESSION_JOURNAL_VERSION ->
                inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.CORRUPT,
                    "SESSION_JOURNAL_REFERENCE_MISMATCH", fingerprintBefore)
            !fingerprintBefore.exists ->
                inspectionForRow(sessionId, rowBefore, RecoveryInspectionStatus.MISSING,
                    "SESSION_JOURNAL_MISSING", fingerprintBefore)
            else -> inspectJournalContents(sessionId, rowBefore, fingerprintBefore)
        }

        val rowAfter = dao.session(sessionId)
        val fingerprintAfter = runCatching { fingerprint(journalFile) }.getOrNull()
        val identityAfter = Triple(imports.activityOrNull(sessionId), imports.assetOrNull(sessionId),
            imports.summaryOrNull(sessionId))
        if (rowAfter?.revision != rowBefore?.revision || fingerprintAfter != fingerprintBefore ||
            identityAfter != Triple(existingActivity, existingAsset, existingSummary)) {
            return inspection.copy(status = RecoveryInspectionStatus.CHANGED, allowedActions = emptySet(),
                reasonCode = "SESSION_CHANGED_DURING_INSPECTION")
        }
        return inspection
    }

    /**
     * Abandon only an explicitly confirmed, unchanged zero-point inspection. The caller must have
     * stopped the location provider and drained its writer before supplying the proof. This keeps
     * the audit row and journal; it only changes the row's state and releases the single active slot.
     */
    @Synchronized fun abandonEmptySession(
        request: AbandonEmptySessionRequest,
        writerQuiescenceProof: WriterQuiescenceProof?,
    ): ActiveSessionRow {
        if (writerQuiescenceProof == null || writerQuiescenceProof.sessionId != request.sessionId) {
            throw EmptySessionAbandonmentRejectedException("WRITER_QUIESCENCE_REQUIRED")
        }
        if (!isCanonicalSessionId(request.sessionId) || request.expectedRevision < 0L ||
            request.expectedJournalSizeBytes <= 0L || !request.expectedJournalSha256.matches(Regex("[0-9a-f]{64}"))) {
            throw EmptySessionAbandonmentRejectedException("INVALID_INSPECTION_RECEIPT")
        }

        val current = dao.session(request.sessionId)
        if (current?.state == "abandoned_empty" && current.activeSlot == null) {
            throw EmptySessionAbandonmentRejectedException("ALREADY_ABANDONED_EMPTY")
        }
        if (current == null || current.revision != request.expectedRevision ||
            writerQuiescenceProof.expectedRevision != current.revision) {
            throw EmptySessionAbandonmentRejectedException("STALE_INSPECTION")
        }
        val inspection = inspectRecovery(request.sessionId, writerQuiescenceProof)
        if (inspection.status != RecoveryInspectionStatus.ZERO_POINT) {
            throw EmptySessionAbandonmentRejectedException(reasonForAbandonRejection(inspection))
        }
        if (inspection.inspectedRevision != request.expectedRevision ||
            inspection.durableSequence != 0L || inspection.durablePointCount != 0L ||
            inspection.confirmedPrefixMatches != true || inspection.journalTail != JournalTail.CLEAN ||
            inspection.validEntryCount != 0 || inspection.journalSizeBytes != request.expectedJournalSizeBytes ||
            inspection.journalSha256 != request.expectedJournalSha256) {
            throw EmptySessionAbandonmentRejectedException("STALE_INSPECTION")
        }

        var abandoned: ActiveSessionRow? = null
        db.runInTransaction {
            val row = dao.session(request.sessionId)
                ?: throw EmptySessionAbandonmentRejectedException("SESSION_NOT_FOUND")
            if (row.revision != request.expectedRevision || row.revision != writerQuiescenceProof.expectedRevision ||
                row.activeSlot != "primary" || row.state !in setOf("starting", "recording", "paused", "recoverable")) {
                throw EmptySessionAbandonmentRejectedException("STALE_INSPECTION")
            }
            if (row.durableSequence != 0L || row.durablePointCount != 0L) {
                throw EmptySessionAbandonmentRejectedException("SESSION_NOT_EMPTY")
            }
            if (row.journalRelativePath != "sessions/${request.sessionId}/track.journal" ||
                row.journalFormatVersion != SESSION_JOURNAL_VERSION) {
                throw EmptySessionAbandonmentRejectedException("JOURNAL_REFERENCE_MISMATCH")
            }
            if (hasIdentityConflict(request.sessionId)) {
                throw EmptySessionAbandonmentRejectedException("IDENTITY_CONFLICT")
            }
            val journalFile = File(root, row.journalRelativePath)
            val before = runCatching { fingerprint(journalFile) }.getOrElse {
                throw EmptySessionAbandonmentRejectedException("JOURNAL_UNAVAILABLE")
            }
            if (!before.exists || before.sizeBytes != request.expectedJournalSizeBytes ||
                before.sha256 != request.expectedJournalSha256) {
                throw EmptySessionAbandonmentRejectedException("JOURNAL_CHANGED")
            }
            val journal = try { SessionJournal(root, request.sessionId, createIfMissing = false).read() }
                catch (_: Exception) { throw EmptySessionAbandonmentRejectedException("JOURNAL_NOT_CLEAN") }
            if (journal.tail != JournalTail.CLEAN || journal.entries.isNotEmpty()) {
                throw EmptySessionAbandonmentRejectedException("JOURNAL_NOT_EMPTY_AND_CLEAN")
            }
            val after = runCatching { fingerprint(journalFile) }.getOrElse {
                throw EmptySessionAbandonmentRejectedException("JOURNAL_UNAVAILABLE")
            }
            if (after != before || after.sizeBytes != request.expectedJournalSizeBytes ||
                after.sha256 != request.expectedJournalSha256) {
                throw EmptySessionAbandonmentRejectedException("JOURNAL_CHANGED")
            }
            if (dao.abandonEmpty(request.sessionId, request.expectedRevision, clock.millis()) != 1) {
                throw EmptySessionAbandonmentRejectedException("STALE_INSPECTION")
            }
            abandoned = dao.session(request.sessionId)
                ?: throw EmptySessionAbandonmentRejectedException("SESSION_NOT_FOUND_AFTER_ABANDON")
        }
        return abandoned ?: throw EmptySessionAbandonmentRejectedException("ABANDONMENT_NOT_COMMITTED")
    }

    /** Explicitly confirmed repair only: retain the original journal and discard no confirmed points. */
    @Synchronized fun repairInspectedSession(
        request: RepairSessionRequest,
        writerQuiescenceProof: WriterQuiescenceProof?,
    ): SessionRepairOutcome {
        if (writerQuiescenceProof == null || writerQuiescenceProof.sessionId != request.sessionId) {
            throw SessionRepairRejectedException("WRITER_QUIESCENCE_REQUIRED")
        }
        if (!isCanonicalSessionId(request.sessionId) || request.expectedRevision < 0L ||
            request.expectedJournalSizeBytes <= 0L || !request.expectedJournalSha256.matches(Regex("[0-9a-f]{64}"))) {
            throw SessionRepairRejectedException("INVALID_INSPECTION_RECEIPT")
        }
        if (writerQuiescenceProof.expectedRevision != request.expectedRevision) {
            throw SessionRepairRejectedException("STALE_INSPECTION")
        }
        val inspection = inspectRecovery(request.sessionId, writerQuiescenceProof)
        if (inspection.inspectedRevision != request.expectedRevision ||
            inspection.journalSizeBytes != request.expectedJournalSizeBytes ||
            inspection.journalSha256 != request.expectedJournalSha256) {
            throw SessionRepairRejectedException("STALE_INSPECTION")
        }
        if (inspection.status != RecoveryInspectionStatus.TAIL_REPAIRABLE ||
            inspection.confirmedPrefixMatches != true || RecoveryAction.REPAIR_TAIL !in inspection.allowedActions) {
            throw SessionRepairRejectedException(inspection.reasonCode ?: "SESSION_TAIL_NOT_REPAIRABLE")
        }
        // The service retains its writer barrier throughout this call. Existing repair checks the
        // checkpoint revision again and publishes a complete backup before truncating the tail.
        return repairAndRecover(request.sessionId, request.expectedRevision)
    }

    /** Startup-only operation: the caller must have stopped every writer for this session. */
    @Synchronized fun repairAndRecover(sessionId: String, revision: Long): SessionRepairOutcome {
        if (requireSession(sessionId).revision != revision) throw CheckpointConflictException()
        val before = recover(sessionId)
        if (before.status == SessionRecoveryStatus.READY) return SessionRepairOutcome(before, null)
        if (before.status !in setOf(SessionRecoveryStatus.JOURNAL_AHEAD, SessionRecoveryStatus.DAMAGED_TAIL)) {
            throw JournalNeedsRecoveryException()
        }
        // Recheck the CAS boundary before changing bytes. A backup survives any later failure.
        if (requireSession(sessionId).revision != revision) throw CheckpointConflictException()
        val repair = SessionJournal(root, sessionId, createIfMissing = false)
            .repairToConfirmedPrefix(before.session.durableSequence, before.session.durablePointCount, syncDirectory)
        val after = recover(sessionId)
        if (after.status != SessionRecoveryStatus.READY) throw JournalNeedsRecoveryException()
        return SessionRepairOutcome(after, repair)
    }

    private fun transition(sessionId: String, revision: Long, from: String, to: String,
        incrementSegment: Boolean): ActiveSessionRow {
        val row = requireSession(sessionId)
        if (row.revision != revision || row.state != from || row.activeSlot != "primary") {
            throw ActiveSessionConflictException()
        }
        val segment = if (incrementSegment) row.currentSegmentNo + 1 else row.currentSegmentNo
        if (dao.transition(sessionId, from, to, segment, null, clock.millis(), revision) != 1) {
            throw ActiveSessionConflictException()
        }
        return requireSession(sessionId)
    }

    private fun requireSession(sessionId: String): ActiveSessionRow =
        dao.session(sessionId) ?: throw ActiveSessionConflictException()

    private fun inspectJournalContents(sessionId: String, row: ActiveSessionRow,
        fingerprint: JournalFileFingerprint): RecoveryInspection {
        val journal = try { SessionJournal(root, sessionId, createIfMissing = false).read() }
        catch (_: FileNotFoundException) {
            return inspectionForRow(sessionId, row, RecoveryInspectionStatus.MISSING, "SESSION_JOURNAL_MISSING", fingerprint)
        } catch (_: JournalFormatException) {
            return inspectionForRow(sessionId, row, RecoveryInspectionStatus.CORRUPT,
                "JOURNAL_HEADER_UNSUPPORTED_OR_DAMAGED", fingerprint)
        } catch (_: Exception) {
            return inspectionForRow(sessionId, row, RecoveryInspectionStatus.CORRUPT, "JOURNAL_SCAN_FAILED", fingerprint)
        }

        val count = row.durablePointCount
        val entries = journal.entries
        val safeCount = count >= 0L && count <= 250_000L
        val prefix = if (safeCount) entries.take(count.toInt()) else emptyList()
        val prefixMatches = safeCount && prefix.size.toLong() == count &&
            row.currentSegmentNo >= 0 && prefix.all { it.sample.segmentIndex <= row.currentSegmentNo } &&
            (if (count == 0L) row.durableSequence == 0L
             else prefix.lastOrNull()?.sample?.sequence == row.durableSequence)
        val unconfirmed = (entries.size - prefix.size).coerceAtLeast(0)
        val common = inspectionForRow(sessionId, row, RecoveryInspectionStatus.CORRUPT,
            "UNCLASSIFIED_JOURNAL_STATE", fingerprint).copy(
                journalTail = journal.tail,
                validEntryCount = entries.size,
                observedLastSequence = entries.lastOrNull()?.sample?.sequence,
                confirmedPrefixMatches = prefixMatches,
                unconfirmedEntryCount = unconfirmed,
            )

        val (status, reason) = when {
            !safeCount || !prefixMatches -> when (journal.tail) {
                JournalTail.CLEAN -> RecoveryInspectionStatus.DB_AHEAD to "ROOM_CHECKPOINT_NOT_FOUND_IN_JOURNAL"
                JournalTail.PARTIAL, JournalTail.CORRUPT ->
                    RecoveryInspectionStatus.CORRUPT to "DAMAGE_OVERLAPS_ROOM_CONFIRMED_PREFIX"
            }
            journal.tail != JournalTail.CLEAN ->
                RecoveryInspectionStatus.TAIL_REPAIRABLE to "DAMAGED_TAIL_AFTER_CONFIRMED_PREFIX"
            entries.size > prefix.size ->
                RecoveryInspectionStatus.TAIL_REPAIRABLE to "UNCONFIRMED_JOURNAL_ENTRIES"
            count == 0L -> RecoveryInspectionStatus.ZERO_POINT to "NO_DURABLE_POINTS"
            count > 0L -> RecoveryInspectionStatus.READY to null
            else -> RecoveryInspectionStatus.CORRUPT to "INVALID_ROOM_CHECKPOINT"
        }
        val actions = when (status) {
            RecoveryInspectionStatus.READY -> setOf(RecoveryAction.RESUME, RecoveryAction.FINISH)
            RecoveryInspectionStatus.ZERO_POINT -> setOf(RecoveryAction.ABANDON_EMPTY)
            RecoveryInspectionStatus.TAIL_REPAIRABLE -> setOf(RecoveryAction.REPAIR_TAIL)
            else -> emptySet()
        }
        return common.copy(status = status, allowedActions = actions, reasonCode = reason)
    }

    private fun isMatchingCompletedIdentity(row: ActiveSessionRow, activity: ActivityRow?, asset: AssetRow?,
        summary: SummaryRow?): Boolean = row.activeSlot == null && activity != null && asset != null &&
        summary != null && row.finalAssetId == row.id && row.finalRelativePath == "tracks/recorded/${row.id}.gpx" &&
        activity.id == row.id && activity.assetId == row.id && activity.summaryId == row.id &&
        asset.id == row.id && summary.id == row.id && summary.assetId == row.id

    private fun inspectionForRow(sessionId: String, row: ActiveSessionRow?, status: RecoveryInspectionStatus,
        reason: String?, fingerprint: JournalFileFingerprint? = null): RecoveryInspection {
        val cleanReady = status == RecoveryInspectionStatus.READY && row != null && row.durablePointCount > 0
        return RecoveryInspection(sessionId, row?.revision, row?.state, row?.activeSlot,
            row?.durableSequence, row?.durablePointCount, row?.currentSegmentNo,
            row?.journalFormatVersion, null, null, null, null, 0,
            fingerprint?.takeIf { it.exists }?.sizeBytes, fingerprint?.sha256,
            status, if (cleanReady) setOf(RecoveryAction.RESUME, RecoveryAction.FINISH) else emptySet(), reason,
            startedAtMs = row?.startedAtMs, lastCheckpointAtMs = row?.lastCheckpointAtMs)
    }

    private fun emptyInspection(sessionId: String, status: RecoveryInspectionStatus, reason: String,
        fingerprint: JournalFileFingerprint? = null): RecoveryInspection =
        inspectionForRow(sessionId, null, status, reason, fingerprint)

    private fun hasIdentityConflict(sessionId: String): Boolean {
        val imports = db.imports()
        return imports.activityOrNull(sessionId) != null || imports.assetOrNull(sessionId) != null ||
            imports.summaryOrNull(sessionId) != null
    }

    private fun reasonForAbandonRejection(inspection: RecoveryInspection): String = when (inspection.status) {
        RecoveryInspectionStatus.BUSY -> "WRITER_QUIESCENCE_REQUIRED"
        RecoveryInspectionStatus.CHANGED -> "STALE_INSPECTION"
        RecoveryInspectionStatus.IDENTITY_CONFLICT -> "IDENTITY_CONFLICT"
        RecoveryInspectionStatus.TAIL_REPAIRABLE -> "JOURNAL_NOT_EMPTY_AND_CLEAN"
        RecoveryInspectionStatus.DB_AHEAD -> "DATABASE_AHEAD_OF_JOURNAL"
        RecoveryInspectionStatus.MISSING -> "JOURNAL_MISSING"
        RecoveryInspectionStatus.CORRUPT -> "JOURNAL_CORRUPT"
        RecoveryInspectionStatus.ZERO_POINT -> "ZERO_POINT_PRECONDITION_FAILED"
        else -> "SESSION_NOT_ZERO_POINT"
    }

    private fun fingerprint(file: File): JournalFileFingerprint {
        if (!file.exists()) return JournalFileFingerprint(false, null, null)
        if (!file.isFile) throw java.io.IOException("JOURNAL_PATH_NOT_FILE")
        val size = file.length()
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        if (file.length() != size) throw java.io.IOException("JOURNAL_CHANGED_WHILE_HASHING")
        val sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        return JournalFileFingerprint(true, size, sha256)
    }

    private fun fileStamp(file: File): JournalFileStamp {
        if (!file.exists()) return JournalFileStamp(false, null, null)
        if (!file.isFile) throw java.io.IOException("JOURNAL_PATH_NOT_FILE")
        return JournalFileStamp(true, file.length(), file.lastModified())
    }

    private fun isCanonicalSessionId(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    private data class JournalFileFingerprint(val exists: Boolean, val sizeBytes: Long?, val sha256: String?)
    private data class JournalFileStamp(val exists: Boolean, val sizeBytes: Long?, val lastModifiedMs: Long?)
}
