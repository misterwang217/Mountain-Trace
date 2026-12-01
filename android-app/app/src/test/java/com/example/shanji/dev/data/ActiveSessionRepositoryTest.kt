package com.example.shanji.dev.data

import androidx.room.Database
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Room
import androidx.room.RoomDatabase
import com.example.shanji.dev.domain.track.*
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Database(entities = [AssetRow::class, SummaryRow::class, ActivityRow::class, ReceiptRow::class,
    PendingRow::class], version = 1, exportSchema = false)
abstract class LegacyImportDatabase : RoomDatabase() { abstract fun imports(): LegacyImportDao }

@Dao
interface LegacyImportDao {
    @Insert fun insertAsset(row: AssetRow)
    @Insert fun insertSummary(row: SummaryRow)
    @Insert fun insertActivity(row: ActivityRow)
    @Insert fun insertReceipt(row: ReceiptRow)
    @Insert fun insertPending(row: PendingRow)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ActiveSessionRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private val context get() = RuntimeEnvironment.getApplication()
    private val databaseName = "session-test-${UUID.randomUUID()}.db"
    private val clock = Clock.fixed(Instant.parse("2026-09-24T00:00:00Z"), ZoneOffset.UTC)
    private fun openDb() = Room.databaseBuilder(context, ImportDatabase::class.java, databaseName)
        .addMigrations(ImportDatabase.MIGRATION_1_2, ImportDatabase.MIGRATION_2_3,
            ImportDatabase.MIGRATION_3_4, ImportDatabase.MIGRATION_4_5).allowMainThreadQueries().build()
    private fun repo() = ActiveSessionRepository(db, root, clock, syncDirectory = {})
    private fun sample(id: String, sequence: Long, segment: Int = 0, elapsed: Long = sequence * 1_000_000_000) =
        RecordedSample(id, sequence, segment, 30.0, 120.0, 1_790_000_000_000 + sequence * 1000,
            elapsed, "gps", null, null, null, 1_790_000_000_050 + sequence * 1000)
    private fun proof(id: String): WriterQuiescenceProof =
        WriterQuiescenceProof(id, db.sessions().session(id)?.revision)
    private fun receipt(inspection: RecoveryInspection) = AbandonEmptySessionRequest(
        inspection.sessionId,
        checkNotNull(inspection.inspectedRevision),
        checkNotNull(inspection.journalSizeBytes),
        checkNotNull(inspection.journalSha256),
    )
    private fun addArchivedPhoneActivity(activityId: String) {
        val assetId = UUID.randomUUID().toString()
        val summaryId = UUID.randomUUID().toString()
        db.imports().insertAsset(AssetRow(assetId, "personal_local:gpx:$assetId:1",
            "tracks/imported/$assetId.gpx", "a".repeat(64), 1, null, 1, 1))
        db.imports().insertSummary(SummaryRow(summaryId, assetId, "summary", 1))
        db.imports().insertActivity(ActivityRow(activityId, assetId, summaryId, "2026-09-20", "source_time",
            "exact", "Asia/Shanghai", 1, 2, 1, 1, title = "旧手机记录", archivedAtMs = 2,
            origin = "gps_recording"))
    }

    @Before fun setup() {
        root = temp.newFolder("private")
        val databaseDirectory = context.getDatabasePath(databaseName).parentFile
        if (databaseDirectory != null && !databaseDirectory.isDirectory) {
            assertTrue(databaseDirectory.mkdirs() || databaseDirectory.isDirectory)
        }
        db = openDb()
        db.openHelper.writableDatabase // Create/open the isolated test database before fixture seeding.
    }
    @After fun teardown() { db.close(); context.deleteDatabase(databaseName) }

    @Test fun oneActiveSlotAndCheckpointSurviveDatabaseReopen() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val started = repository.start(id)
        assertEquals("starting", started.state)
        assertEquals(started, repository.start(id))
        assertThrows(ActiveSessionConflictException::class.java) { repository.start(UUID.randomUUID().toString()) }
        val recording = repository.beginRecording(id, started.revision)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy()).status)
        val durable = db.sessions().session(id)!!
        assertEquals(1, durable.durableSequence)
        assertEquals(1, durable.durablePointCount)
        assertNotNull(durable.lastCheckpointAtMs)
        assertEquals(SampleDecisionStatus.REJECTED_ORDER,
            repository.appendCheckpoint(id, durable.revision, sample(id, 1), SampleQualityPolicy()).status)
        assertEquals(durable, db.sessions().session(id))
        val paused = repository.pause(id, durable.revision)
        assertThrows(CheckpointConflictException::class.java) {
            repository.appendCheckpoint(id, paused.revision, sample(id, 2), SampleQualityPolicy())
        }
        val resumed = repository.resume(id, paused.revision)
        assertEquals(1, resumed.currentSegmentNo)
        repository.appendCheckpoint(id, resumed.revision, sample(id, 2, segment = 1, elapsed = 100), SampleQualityPolicy())
        db.close()
        db = openDb()
        val recovered = repo().recover(id)
        assertEquals(SessionRecoveryStatus.READY, recovered.status)
        assertEquals("recoverable", recovered.session.state)
        assertEquals(listOf(1L, 2L), recovered.durableEntries.map { it.sample.sequence })
        assertEquals(2, recovered.session.durablePointCount)
        assertEquals(2, repo().resume(id, recovered.session.revision).currentSegmentNo)
    }

    @Test fun progressSnapshotChecksPrefixAndStaleCheckpoint() {
        val id = UUID.randomUUID().toString()
        val started = repo().start(id)
        val recording = repo().beginRecording(id, started.revision)
        repo().appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val row = db.sessions().session(id)!!

        val available = repo().readConfirmedProgressSnapshot(id, row.durableSequence, row.durablePointCount)
            as ConfirmedProgressSnapshotResult.Available
        assertEquals(id, available.snapshot.sessionId)
        assertEquals(row.revision, available.snapshot.sessionRevision)
        assertEquals(1, available.snapshot.samples.size)
        assertEquals(1L, available.snapshot.samples.single().sequence)
        assertEquals(JournalTail.CLEAN, available.snapshot.journalTail)
        assertThrows(UnsupportedOperationException::class.java) {
            (available.snapshot.samples as MutableList<RecordedSample>).clear()
        }

        val stale = repo().readConfirmedProgressSnapshot(id, row.durableSequence + 1, row.durablePointCount)
            as ConfirmedProgressSnapshotResult.Unavailable
        assertEquals("CHECKPOINT_MISMATCH", stale.reasonCode)
        assertEquals(row, db.sessions().session(id))
    }

    @Test fun progressSnapshotDoesNotExposeCleanButUnconfirmedJournalTail() {
        val id = UUID.randomUUID().toString()
        val started = repo().start(id)
        val recording = repo().beginRecording(id, started.revision)
        repo().appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val row = db.sessions().session(id)!!
        SessionJournal(root, id, createIfMissing = false).append(sample(id, 2), SampleQualityPolicy())
        val journalFile = File(root, row.journalRelativePath)
        val journalBytesBefore = journalFile.readBytes()

        val result = repo().readConfirmedProgressSnapshot(id, row.durableSequence, row.durablePointCount)

        assertEquals(ConfirmedProgressSnapshotResult.Unavailable("CHECKPOINT_CONTENT_MISMATCH"), result)
        assertArrayEquals(journalBytesBefore, journalFile.readBytes())
        assertEquals(row, db.sessions().session(id))
    }

    @Test fun progressSnapshotRejectsDamagedTailWithoutRepairingIt() {
        val id = UUID.randomUUID().toString()
        val started = repo().start(id)
        val recording = repo().beginRecording(id, started.revision)
        repo().appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val row = db.sessions().session(id)!!
        val journalFile = File(root, row.journalRelativePath)
        FileOutputStream(journalFile, true).use { it.write(byteArrayOf(0, 0)) }
        val damagedBytes = journalFile.readBytes()

        val result = repo().readConfirmedProgressSnapshot(id, row.durableSequence, row.durablePointCount)

        assertEquals(ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_TAIL_NOT_CLEAN"), result)
        assertArrayEquals(damagedBytes, journalFile.readBytes())
        assertEquals(row, db.sessions().session(id))
    }

    @Test fun progressSnapshotRejectsBadJournalReference() {
        val id = UUID.randomUUID().toString()
        val started = repo().start(id)
        val recording = repo().beginRecording(id, started.revision)
        repo().appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val row = db.sessions().session(id)!!
        val journalFile = File(root, row.journalRelativePath)
        val bytesBefore = journalFile.readBytes()

        db.openHelper.writableDatabase.execSQL(
            "UPDATE active_sessions SET journalRelativePath=? WHERE id=?",
            arrayOf<Any?>("sessions/$id/other.journal", id),
        )
        val badPath = repo().readConfirmedProgressSnapshot(id, row.durableSequence, row.durablePointCount)
        assertEquals(ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_REFERENCE_MISMATCH"), badPath)
        assertArrayEquals(bytesBefore, journalFile.readBytes())

        db.openHelper.writableDatabase.execSQL(
            "UPDATE active_sessions SET journalRelativePath=?, journalFormatVersion=? WHERE id=?",
            arrayOf<Any?>(row.journalRelativePath, "session-journal/future", id),
        )
        val badVersion = repo().readConfirmedProgressSnapshot(id, row.durableSequence, row.durablePointCount)
        assertEquals(ConfirmedProgressSnapshotResult.Unavailable("JOURNAL_REFERENCE_MISMATCH"), badVersion)
        assertArrayEquals(bytesBefore, journalFile.readBytes())
    }

    @Test fun inspectReadyIsReadOnlyAndOnlyReadyOffersContinueActions() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(id, repository.start(id).revision)
        addArchivedPhoneActivity(UUID.randomUUID().toString())
        repository.appendCheckpoint(id, recording.revision, sample(id, 1, segment = 0), SampleQualityPolicy())
        val rowBefore = db.sessions().session(id)!!
        val journal = SessionJournal(root, id, createIfMissing = false).file
        val bytesBefore = journal.readBytes()

        val result = repository.inspectRecovery(id, proof(id))

        assertEquals(RecoveryInspectionStatus.READY, result.status)
        assertEquals(rowBefore.revision, result.inspectedRevision)
        assertEquals(rowBefore.startedAtMs, result.startedAtMs)
        assertEquals(rowBefore.lastCheckpointAtMs, result.lastCheckpointAtMs)
        assertEquals(1L, result.durablePointCount)
        assertEquals(1L, result.durableSequence)
        assertEquals(0, result.currentSegmentNo)
        assertEquals(1, result.validEntryCount)
        assertTrue(result.confirmedPrefixMatches == true)
        assertEquals(setOf(RecoveryAction.RESUME, RecoveryAction.FINISH), result.allowedActions)
        assertEquals(rowBefore, db.sessions().session(id))
        assertArrayEquals(bytesBefore, journal.readBytes())
        assertEquals(1, db.imports().activities().size) // The unrelated archived phone activity is untouched.
    }

    @Test fun inspectWithoutQuiescenceProofIsBusyAndDoesNotChangeSession() {
        val id = UUID.randomUUID().toString()
        val row = repo().start(id)
        val journal = SessionJournal(root, id, createIfMissing = false).file
        val bytes = journal.readBytes()

        val result = repo().inspectRecovery(id, null)

        assertEquals(RecoveryInspectionStatus.BUSY, result.status)
        assertTrue(result.allowedActions.isEmpty())
        assertEquals(row, db.sessions().session(id))
        assertArrayEquals(bytes, journal.readBytes())
    }

    @Test fun inspectHeaderOnlySessionOffersOnlyExplicitEmptyAbandonment() {
        val id = UUID.randomUUID().toString()
        val row = repo().start(id)
        val journal = SessionJournal(root, id, createIfMissing = false).file
        val bytes = journal.readBytes()

        val result = repo().inspectRecovery(id, proof(id))

        assertEquals(RecoveryInspectionStatus.ZERO_POINT, result.status)
        assertEquals(0L, result.durablePointCount)
        assertEquals(0, result.validEntryCount)
        assertTrue(result.confirmedPrefixMatches == true)
        assertEquals(setOf(RecoveryAction.ABANDON_EMPTY), result.allowedActions)
        assertEquals(row, db.sessions().session(id))
        assertArrayEquals(bytes, journal.readBytes())
    }

    @Test fun abandonEmptyKeepsAuditAndReleasesSlot() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val row = repository.start(id)
        val journal = SessionJournal(root, id, createIfMissing = false).file
        val journalBytes = journal.readBytes()
        val inspection = repository.inspectRecovery(id, proof(id))
        assertEquals(RecoveryInspectionStatus.ZERO_POINT, inspection.status)
        assertEquals(setOf(RecoveryAction.ABANDON_EMPTY), inspection.allowedActions)

        val abandoned = repository.abandonEmptySession(receipt(inspection), proof(id))

        assertEquals("abandoned_empty", abandoned.state)
        assertNull(abandoned.activeSlot)
        assertEquals("user_abandoned_empty", abandoned.recoveryReason)
        assertEquals("EMPTY_SESSION_ABANDONED_BY_USER", abandoned.failureCode)
        assertEquals(row.revision + 1, abandoned.revision)
        assertEquals(abandoned, db.sessions().session(id))
        assertArrayEquals(journalBytes, journal.readBytes())
        assertTrue(db.imports().activities().isEmpty())
        assertTrue(db.imports().assets().isEmpty())
        assertNull(db.imports().summaryOrNull(id))
        assertFalse(File(root, "tracks/recorded/$id.gpx").exists())
        assertEquals(RecoveryInspectionStatus.ALREADY_ABANDONED_EMPTY,
            repository.inspectRecovery(id, proof(id)).status)
        assertThrows(EmptySessionAbandonmentRejectedException::class.java) {
            repository.abandonEmptySession(receipt(inspection), proof(id))
        }.also { assertEquals("ALREADY_ABANDONED_EMPTY", it.reasonCode) }
        assertEquals(abandoned, db.sessions().session(id))
        assertArrayEquals(journalBytes, journal.readBytes())

        val nextId = UUID.randomUUID().toString()
        assertEquals("starting", repository.start(nextId).state)
    }

    @Test fun abandonRejectsBusyStaleNonemptyAndDamagedReceiptsWithoutWrites() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val started = repository.start(id)
        val journal = SessionJournal(root, id, createIfMissing = false).file
        val bytes = journal.readBytes()
        val fresh = repository.inspectRecovery(id, proof(id))
        assertThrows(EmptySessionAbandonmentRejectedException::class.java) {
            repository.abandonEmptySession(receipt(fresh), null)
        }.also { assertEquals("WRITER_QUIESCENCE_REQUIRED", it.reasonCode) }
        val stale = receipt(fresh).copy(expectedRevision = started.revision + 1)
        assertThrows(EmptySessionAbandonmentRejectedException::class.java) {
            repository.abandonEmptySession(stale, proof(id))
        }.also { assertEquals("STALE_INSPECTION", it.reasonCode) }
        assertEquals(started, db.sessions().session(id))
        assertArrayEquals(bytes, journal.readBytes())

        val recording = repository.beginRecording(id, started.revision)
        repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val nonempty = repository.inspectRecovery(id, proof(id))
        val nonemptyRow = db.sessions().session(id)!!
        val nonemptyBytes = journal.readBytes()
        assertThrows(EmptySessionAbandonmentRejectedException::class.java) {
            repository.abandonEmptySession(receipt(nonempty), proof(id))
        }
        assertEquals(nonemptyRow, db.sessions().session(id))
        assertArrayEquals(nonemptyBytes, journal.readBytes())
    }

    @Test fun abandonRejectsDamagedEmptyJournalWithoutWrites() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        repository.start(id)
        val journal = SessionJournal(root, id, createIfMissing = false).file
        FileOutputStream(journal, true).use { it.write(byteArrayOf(1, 2)) }
        val damagedRow = db.sessions().session(id)!!
        val damagedBytes = journal.readBytes()
        val damaged = repository.inspectRecovery(id, proof(id))
        assertEquals(RecoveryInspectionStatus.TAIL_REPAIRABLE, damaged.status)
        assertThrows(EmptySessionAbandonmentRejectedException::class.java) {
            repository.abandonEmptySession(receipt(damaged), proof(id))
        }
        assertEquals(damagedRow, db.sessions().session(id))
        assertArrayEquals(damagedBytes, journal.readBytes())
    }

    @Test fun abandonRejectsIdentityCollisionWithoutWrites() {
        val collisionId = UUID.randomUUID().toString()
        val repository = repo()
        repository.start(collisionId)
        addArchivedPhoneActivity(collisionId)
        val collisionRow = db.sessions().session(collisionId)!!
        val collisionFile = SessionJournal(root, collisionId, createIfMissing = false).file
        val collisionBytes = collisionFile.readBytes()
        val collision = repository.inspectRecovery(collisionId, proof(collisionId))
        assertEquals(RecoveryInspectionStatus.IDENTITY_CONFLICT, collision.status)
        assertThrows(EmptySessionAbandonmentRejectedException::class.java) {
            repository.abandonEmptySession(receipt(collision), proof(collisionId))
        }
        assertEquals(collisionRow, db.sessions().session(collisionId))
        assertArrayEquals(collisionBytes, collisionFile.readBytes())
    }

    @Test fun inspectUnconfirmedJournalTailWithoutRepairingIt() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val journal = SessionJournal(root, id, createIfMissing = false)
        journal.append(sample(id, 2), SampleQualityPolicy())
        val row = db.sessions().session(id)!!
        val bytes = journal.file.readBytes()

        val result = repository.inspectRecovery(id, proof(id))

        assertEquals(RecoveryInspectionStatus.TAIL_REPAIRABLE, result.status)
        assertEquals(1L, result.durablePointCount)
        assertEquals(2, result.validEntryCount)
        assertEquals(1, result.unconfirmedEntryCount)
        assertTrue(result.confirmedPrefixMatches == true)
        assertEquals(setOf(RecoveryAction.REPAIR_TAIL), result.allowedActions)
        assertEquals(row, db.sessions().session(id))
        assertArrayEquals(bytes, journal.file.readBytes())
    }

    @Test fun inspectDamagedTailAfterCheckpointWithoutRepairingIt() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val journal = SessionJournal(root, id, createIfMissing = false)
        FileOutputStream(journal.file, true).use { it.write(byteArrayOf(1, 2)) }
        val before = journal.file.readBytes()

        val result = repository.inspectRecovery(id, proof(id))

        assertEquals(RecoveryInspectionStatus.TAIL_REPAIRABLE, result.status)
        assertEquals(JournalTail.PARTIAL, result.journalTail)
        assertEquals(1, result.validEntryCount)
        assertEquals(0, result.unconfirmedEntryCount)
        assertTrue(result.confirmedPrefixMatches == true)
        assertEquals(setOf(RecoveryAction.REPAIR_TAIL), result.allowedActions)
        assertArrayEquals(before, journal.file.readBytes())
    }

    @Test fun inspectDatabaseAheadWithoutRepair() {
        val aheadId = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(aheadId, repository.start(aheadId).revision)
        repository.appendCheckpoint(aheadId, recording.revision, sample(aheadId, 1), SampleQualityPolicy())
        val aheadRow = db.sessions().session(aheadId)!!
        assertEquals(1, db.sessions().checkpoint(aheadId, 2, 0, clock.millis(), aheadRow.revision))
        val aheadAfterMutation = db.sessions().session(aheadId)!!
        val aheadBytes = SessionJournal(root, aheadId, createIfMissing = false).file.readBytes()
        val ahead = repository.inspectRecovery(aheadId, proof(aheadId))
        assertEquals(RecoveryInspectionStatus.DB_AHEAD, ahead.status)
        assertTrue(ahead.allowedActions.isEmpty())
        assertEquals(aheadAfterMutation, db.sessions().session(aheadId))
        assertArrayEquals(aheadBytes, SessionJournal(root, aheadId, createIfMissing = false).file.readBytes())
    }

    @Test fun inspectMissingJournalWithoutRecreatingIt() {
        val missingId = UUID.randomUUID().toString()
        val missingRow = repo().start(missingId)
        val missingFile = File(root, missingRow.journalRelativePath)
        assertTrue(missingFile.delete())
        val missing = repo().inspectRecovery(missingId, proof(missingId))
        assertEquals(RecoveryInspectionStatus.MISSING, missing.status)
        assertFalse(missingFile.exists())
        assertTrue(missing.allowedActions.isEmpty())
    }

    @Test fun inspectCorruptJournalHeaderWithoutRepairingIt() {
        val corruptId = UUID.randomUUID().toString()
        repo().start(corruptId)
        val corruptFile = File(root, "sessions/$corruptId/track.journal")
        val corruptBytes = byteArrayOf(1, 2, 3, 4)
        corruptFile.writeBytes(corruptBytes)
        val corrupt = repo().inspectRecovery(corruptId, proof(corruptId))
        assertEquals(RecoveryInspectionStatus.CORRUPT, corrupt.status)
        assertTrue(corrupt.allowedActions.isEmpty())
        assertArrayEquals(corruptBytes, corruptFile.readBytes())
    }

    @Test fun inspectDoesNotAssociateDifferentIdArchivedPhoneActivity() {
        val unrelatedSessionId = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(unrelatedSessionId,
            repository.start(unrelatedSessionId).revision)
        addArchivedPhoneActivity(UUID.randomUUID().toString())
        repository.appendCheckpoint(unrelatedSessionId, recording.revision,
            sample(unrelatedSessionId, 1), SampleQualityPolicy())
        val unrelated = repository.inspectRecovery(unrelatedSessionId, proof(unrelatedSessionId))
        assertEquals(RecoveryInspectionStatus.READY, unrelated.status)
        assertEquals(1, db.imports().activities().size)
    }

    @Test fun inspectRejectsExactActivityIdentityCollision() {
        val collisionId = UUID.randomUUID().toString()
        repo().start(collisionId)
        db.imports().insertAsset(AssetRow(collisionId, "personal_local:gpx:$collisionId:1",
            "tracks/imported/$collisionId.gpx", "b".repeat(64), 1, null, 1, 1))
        db.imports().insertSummary(SummaryRow(collisionId, collisionId, "summary", 1))
        db.imports().insertActivity(ActivityRow(collisionId, collisionId, collisionId, "2026-09-20",
            "source_time", "exact", "Asia/Shanghai", 1, 2, 1, 1, archivedAtMs = 2, origin = "gps_recording"))

        val result = repo().inspectRecovery(collisionId, proof(collisionId))
        assertEquals(RecoveryInspectionStatus.IDENTITY_CONFLICT, result.status)
        assertTrue(result.allowedActions.isEmpty())
        assertEquals(1, db.imports().activities().size)
    }

    @Test fun inspectDetectsOrphanJournalAndStaleProof() {
        val orphanId = UUID.randomUUID().toString()
        val orphan = SessionJournal(root, orphanId).file
        val orphanBytes = orphan.readBytes()
        val orphanResult = repo().inspectRecovery(orphanId, WriterQuiescenceProof(orphanId, null))
        assertEquals(RecoveryInspectionStatus.ORPHAN_JOURNAL, orphanResult.status)
        assertArrayEquals(orphanBytes, orphan.readBytes())
        val idleId = UUID.randomUUID().toString()
        assertEquals(RecoveryInspectionStatus.NO_ACTIVE_SESSION,
            repo().inspectRecovery(idleId, WriterQuiescenceProof(idleId, null)).status)

        val id = UUID.randomUUID().toString()
        val repository = repo()
        val started = repository.start(id)
        val staleProof = WriterQuiescenceProof(id, started.revision)
        repository.beginRecording(id, started.revision)
        val row = db.sessions().session(id)!!
        val bytes = SessionJournal(root, id, createIfMissing = false).file.readBytes()
        val stale = repository.inspectRecovery(id, staleProof)
        assertEquals(RecoveryInspectionStatus.CHANGED, stale.status)
        assertTrue(stale.allowedActions.isEmpty())
        assertEquals(row, db.sessions().session(id))
        assertArrayEquals(bytes, SessionJournal(root, id, createIfMissing = false).file.readBytes())
    }

    @Test fun inspectFinalizingAndCompletedSessionByExactIdentity() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val row = db.sessions().session(id)!!
        assertEquals(1, db.sessions().beginFinalization(id, row.state, id,
            "tracks/recorded/$id.gpx", clock.millis(), row.revision))

        val pending = repository.inspectRecovery(id, proof(id))
        assertEquals(RecoveryInspectionStatus.FINALIZATION_PENDING, pending.status)
        assertEquals(setOf(RecoveryAction.FINISH), pending.allowedActions)

        val finalizing = db.sessions().session(id)!!
        RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {})
            .complete(id, finalizing.revision)
        val completed = repository.inspectRecovery(id, proof(id))
        assertEquals(RecoveryInspectionStatus.ALREADY_COMPLETED, completed.status)
        assertTrue(completed.allowedActions.isEmpty())
        assertEquals("completed", db.sessions().session(id)!!.state)
    }

    @Test fun inspectPublishedWithoutJournal() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val row = db.sessions().session(id)!!
        assertThrows(java.io.IOException::class.java) {
            RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {}, boundary = {
                if (it == FinalizationBoundary.FILE_PUBLISHED) throw java.io.IOException("interrupted")
            }).complete(id, row.revision)
        }
        assertTrue(SessionJournal(root, id, createIfMissing = false).file.delete())
        val intentRow = db.sessions().session(id)!!
        val gpx = File(root, "tracks/recorded/$id.gpx")
        val manifest = File(root, "sessions/$id/finalize.manifest")
        val gpxBytes = gpx.readBytes()
        val manifestBytes = manifest.readBytes()
        val pending = repository.inspectRecovery(id, proof(id))
        assertEquals(RecoveryInspectionStatus.FINALIZATION_PENDING, pending.status)
        assertEquals(setOf(RecoveryAction.FINISH), pending.allowedActions)
        assertEquals(0L, pending.journalSizeBytes)
        assertNull(pending.journalSha256)
        assertEquals(intentRow, db.sessions().session(id))
        assertArrayEquals(gpxBytes, gpx.readBytes())
        assertArrayEquals(manifestBytes, manifest.readBytes())
        RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {})
            .complete(id, pending.inspectedRevision!!)
        assertEquals("completed", db.sessions().session(id)!!.state)
        assertArrayEquals(gpxBytes, gpx.readBytes())
    }

    @Test fun rejectInvalidFinalizeIntent() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val row = db.sessions().session(id)!!
        val stale = proof(id)
        db.sessions().beginFinalization(id, row.state, id, "tracks/recorded/wrong.gpx", clock.millis(), row.revision)
        assertEquals(RecoveryInspectionStatus.CHANGED, repository.inspectRecovery(id, stale).status)
        val before = db.sessions().session(id)
        val rejected = repository.inspectRecovery(id, proof(id))
        assertEquals(RecoveryInspectionStatus.IDENTITY_CONFLICT, rejected.status)
        assertTrue(rejected.allowedActions.isEmpty())
        assertEquals(before, db.sessions().session(id))
    }

    @Test fun uncommittedJournalFrameDoesNotAdvanceDatabase() {
        val id = UUID.randomUUID().toString()
        val recording = repo().beginRecording(id, repo().start(id).revision)
        repo().appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        SessionJournal(root, id, createIfMissing = false).append(sample(id, 2), SampleQualityPolicy())
        val result = repo().recover(id)
        assertEquals(SessionRecoveryStatus.JOURNAL_AHEAD, result.status)
        assertEquals(listOf(1L), result.durableEntries.map { it.sample.sequence })
        assertEquals(1, db.sessions().session(id)!!.durableSequence)
        assertThrows(CheckpointConflictException::class.java) {
            repo().appendCheckpoint(id, db.sessions().session(id)!!.revision, sample(id, 3), SampleQualityPolicy())
        }
    }

    @Test fun partialTailAndDatabaseAheadRemainExplicit() {
        val id = UUID.randomUUID().toString()
        val recording = repo().beginRecording(id, repo().start(id).revision)
        repo().appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val journal = SessionJournal(root, id, createIfMissing = false)
        journal.append(sample(id, 2), SampleQualityPolicy())
        RandomAccessFile(journal.file, "rw").use { it.setLength(it.length() - 1) }
        val damaged = repo().recover(id)
        assertEquals(SessionRecoveryStatus.DAMAGED_TAIL, damaged.status)
        assertEquals(JournalTail.PARTIAL, damaged.journalTail)
        assertEquals(1, damaged.durableEntries.size)
        assertThrows(JournalNeedsRecoveryException::class.java) {
            repo().appendCheckpoint(id, db.sessions().session(id)!!.revision, sample(id, 3), SampleQualityPolicy())
        }
        val row = db.sessions().session(id)!!
        assertEquals(1, db.sessions().checkpoint(id, 2, 0, clock.millis(), row.revision))
        assertEquals(SessionRecoveryStatus.DATABASE_AHEAD, repo().recover(id).status)
    }

    @Test fun repairUncommittedFrame() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val journal = SessionJournal(root, id, createIfMissing = false)
        val confirmedLength = journal.file.length()
        journal.append(sample(id, 2), SampleQualityPolicy())
        val original = journal.file.readBytes()
        val revision = db.sessions().session(id)!!.revision
        assertThrows(CheckpointConflictException::class.java) { repository.repairAndRecover(id, revision - 1) }
        assertArrayEquals(original, journal.file.readBytes())
        val outcome = repository.repairAndRecover(id, revision)
        assertEquals(SessionRecoveryStatus.READY, outcome.recovery.status)
        assertEquals("recoverable", outcome.recovery.session.state)
        assertEquals(1, outcome.repair!!.discardedFrames)
        assertArrayEquals(original, File(root, outcome.repair.preservedRelativePath!!).readBytes())
        assertEquals(confirmedLength, journal.file.length())
        assertEquals(1, outcome.recovery.durableEntries.size)
        assertNull(repository.repairAndRecover(id, outcome.recovery.session.revision).repair)
        assertEquals(1, repository.resume(id, outcome.recovery.session.revision).currentSegmentNo)
    }

    @Test fun damagedTailCanBeRepairedButDatabaseAheadCannot() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        val journal = SessionJournal(root, id, createIfMissing = false)
        journal.append(sample(id, 2), SampleQualityPolicy())
        RandomAccessFile(journal.file, "rw").use { it.setLength(it.length() - 1) }
        val damaged = journal.file.readBytes()
        val revision = db.sessions().session(id)!!.revision
        val outcome = repository.repairAndRecover(id, revision)
        assertEquals(JournalTail.PARTIAL, outcome.repair!!.previousTail)
        assertArrayEquals(damaged, File(root, outcome.repair.preservedRelativePath!!).readBytes())
        assertEquals(SessionRecoveryStatus.READY, outcome.recovery.status)
        val resumed = repository.resume(id, outcome.recovery.session.revision)
        assertEquals(1, db.sessions().checkpoint(id, 2, resumed.currentSegmentNo, clock.millis(), resumed.revision))
        val before = journal.file.readBytes()
        assertThrows(JournalNeedsRecoveryException::class.java) {
            repository.repairAndRecover(id, db.sessions().session(id)!!.revision)
        }
        assertArrayEquals(before, journal.file.readBytes())
    }

    @Test fun missingJournalCannotBeRepairedOrRecreated() {
        val id = UUID.randomUUID().toString()
        val repository = repo()
        val started = repository.start(id)
        val journal = File(root, started.journalRelativePath)
        assertTrue(journal.delete())
        assertThrows(JournalNeedsRecoveryException::class.java) {
            repository.repairAndRecover(id, started.revision)
        }
        assertFalse(journal.exists())
        assertEquals(SessionRecoveryStatus.JOURNAL_MISSING, repository.recover(id).status)
    }

    @Test fun v1MigrationPreservesImportedArchiveAndAddsEmptySessionTable() {
        db.close()
        context.deleteDatabase(databaseName) // Remove this test's empty setup DB before creating the v1 fixture.
        val legacy = Room.databaseBuilder(context, LegacyImportDatabase::class.java, databaseName)
            .allowMainThreadQueries().build()
        val assetId = UUID.randomUUID().toString()
        val summaryId = UUID.randomUUID().toString()
        val activityId = UUID.randomUUID().toString()
        legacy.imports().insertAsset(AssetRow(assetId, "personal_local:gpx:hash:1", "tracks/imported/$assetId.gpx",
            "hash", 1, "old.gpx", 1, 1))
        legacy.imports().insertSummary(SummaryRow(summaryId, assetId, "legacy-summary", 1))
        legacy.imports().insertActivity(ActivityRow(activityId, assetId, summaryId, "2026-09-23", "imported_on",
            "unknown", null, null, null, 1, 1))
        legacy.imports().insertReceipt(ReceiptRow(UUID.randomUUID().toString(), "personal_local:gpx:hash:1", activityId, 1))
        val pendingId = UUID.randomUUID().toString()
        legacy.imports().insertPending(PendingRow(pendingId, UUID.randomUUID().toString(),
            "personal_local:gpx:pending:1", "pending", 1, "pending.gpx", "pending-summary",
            "2026-09-23", "imported_on", "unknown", null, null, null, 1))
        legacy.close()
        db = openDb()
        assertEquals(assetId, db.imports().assets().single().id)
        assertEquals(activityId, db.imports().activities().single().id)
        assertEquals(pendingId, db.imports().pendingImports().single().operationId)
        assertTrue(db.imports().activityPhotos(activityId).isEmpty())
        assertNull(db.sessions().active())
        assertEquals("starting", repo().start(UUID.randomUUID().toString()).state)
    }
}
