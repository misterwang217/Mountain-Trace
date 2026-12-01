package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.*
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionTailRepairTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var repository: ActiveSessionRepository
    private val context get() = RuntimeEnvironment.getApplication()
    private val databaseName = "tail-repair-${UUID.randomUUID()}.db"
    private val id = UUID.randomUUID().toString()
    private val journal get() = File(root, "sessions/$id/track.journal")
    private fun openDb() = Room.databaseBuilder(context, ImportDatabase::class.java, databaseName)
        .allowMainThreadQueries().build().also { it.openHelper.writableDatabase }
    private fun reopen() {
        db.close()
        db = openDb()
        repository = ActiveSessionRepository(db, root, syncDirectory = {})
    }
    private fun sample(sequence: Long) = RecordedSample(id, sequence, 0, 30.0, 120.0,
        1_790_000_000_000 + sequence * 1000, sequence * 1_000_000_000,
        "gps", null, null, null, 1_790_000_000_050 + sequence * 1000)
    private fun proof() = WriterQuiescenceProof(id, db.sessions().session(id)?.revision)
    private fun inspect() = repository.inspectRecovery(id, proof())
    private fun receipt() = inspect().let {
        RepairSessionRequest(id, checkNotNull(it.inspectedRevision),
            checkNotNull(it.journalSizeBytes), checkNotNull(it.journalSha256))
    }
    private fun seed(confirmed: Boolean = true) {
        val recording = repository.beginRecording(id, repository.start(id).revision)
        if (confirmed) repository.appendCheckpoint(id, recording.revision, sample(1), SampleQualityPolicy())
        SessionJournal(root, id, createIfMissing = false).append(sample(if (confirmed) 2 else 1), SampleQualityPolicy())
    }
    private fun reject(request: RepairSessionRequest, expectedReason: String? = null,
        barrier: WriterQuiescenceProof? = proof()) {
        val bytes = journal.readBytes()
        val row = db.sessions().session(id)
        val files = journal.parentFile!!.listFiles()!!.map { it.name }.sorted()
        val error = assertThrows(SessionRepairRejectedException::class.java) {
            repository.repairInspectedSession(request, barrier)
        }
        if (expectedReason != null) assertEquals(expectedReason, error.reasonCode)
        assertArrayEquals(bytes, journal.readBytes())
        assertEquals(row, db.sessions().session(id))
        assertEquals(files, journal.parentFile!!.listFiles()!!.map { it.name }.sorted())
    }
    @Before fun setup() {
        root = temp.newFolder("private")
        val directory = context.getDatabasePath(databaseName).parentFile!!
        assertTrue(directory.isDirectory || directory.mkdirs())
        db = openDb()
        repository = ActiveSessionRepository(db, root, syncDirectory = {})
    }
    @After fun teardown() { db.close(); context.deleteDatabase(databaseName) }

    @Test fun repairReopenThenFinish() {
        val recording = repository.beginRecording(id, repository.start(id).revision)
        val confirmed = sample(1)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            repository.appendCheckpoint(id, recording.revision, confirmed, SampleQualityPolicy()).status)
        val durable = db.sessions().session(id)!!
        val rawJournal = SessionJournal(root, id, createIfMissing = false)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            rawJournal.append(sample(2).copy(longitudeDeg = 120.1), SampleQualityPolicy()).status)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            rawJournal.append(sample(3).copy(longitudeDeg = 120.1), SampleQualityPolicy()).status)
        RandomAccessFile(journal, "rw").use { it.setLength(it.length() - 1) }
        val original = journal.readBytes()

        reopen()
        assertEquals(durable, db.sessions().session(id))
        val inspection = inspect()
        assertEquals(RecoveryInspectionStatus.TAIL_REPAIRABLE, inspection.status)
        assertEquals(JournalTail.PARTIAL, inspection.journalTail)
        assertEquals(true, inspection.confirmedPrefixMatches)
        assertEquals(1L, inspection.durableSequence)
        assertEquals(1L, inspection.durablePointCount)
        assertEquals(1, inspection.unconfirmedEntryCount)
        assertEquals(setOf(RecoveryAction.REPAIR_TAIL), inspection.allowedActions)
        val unavailable = repository.readConfirmedProgressSnapshot(id, 1, 1)
            as ConfirmedProgressSnapshotResult.Unavailable
        assertEquals("JOURNAL_TAIL_NOT_CLEAN", unavailable.reasonCode)
        assertArrayEquals(original, journal.readBytes())
        assertEquals(durable, db.sessions().session(id))
        assertTrue(db.imports().activities().isEmpty())

        val repaired = repository.repairInspectedSession(receipt(), proof())
        val backup = File(root, repaired.repair!!.preservedRelativePath!!)
        assertArrayEquals(original, backup.readBytes())
        assertEquals(1, repaired.repair!!.discardedFrames)
        assertEquals(listOf(confirmed), repaired.recovery.durableEntries.map { it.sample })
        assertEquals("recoverable", repaired.recovery.session.state)
        assertEquals("primary", repaired.recovery.session.activeSlot)
        val repairedRow = repaired.recovery.session

        reopen()
        assertEquals(repairedRow, db.sessions().session(id))
        assertEquals(RecoveryInspectionStatus.READY, inspect().status)
        assertEquals(setOf(RecoveryAction.RESUME, RecoveryAction.FINISH), inspect().allowedActions)
        val available = repository.readConfirmedProgressSnapshot(id, 1, 1)
            as ConfirmedProgressSnapshotResult.Available
        assertEquals(id, available.snapshot.sessionId)
        assertEquals(1L, available.snapshot.durableSequence)
        assertEquals(1L, available.snapshot.durablePointCount)
        assertEquals(listOf(confirmed), available.snapshot.samples)
        assertArrayEquals(original, backup.readBytes())
        assertTrue(db.imports().activities().isEmpty())
        assertThrows(CheckpointConflictException::class.java) {
            repository.appendCheckpoint(id, repairedRow.revision, sample(2), SampleQualityPolicy())
        }
        assertEquals(repairedRow, db.sessions().session(id))

        val resumed = repository.resume(id, repairedRow.revision)
        assertEquals(1, resumed.currentSegmentNo)
        val continued = sample(2).copy(segmentIndex = 1, longitudeDeg = 120.2,
            elapsedRealtimeNanos = 100)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            repository.appendCheckpoint(id, resumed.revision, continued, SampleQualityPolicy()).status)
        val completed = RecordedSessionFinalizer(db, root, zone = java.time.ZoneOffset.UTC,
            syncDirectory = {}).complete(id, db.sessions().session(id)!!.revision)
        val asset = db.imports().asset(id)
        val gpx = File(root, asset.relativePath)
        val gpxBytes = gpx.readBytes()
        assertNull(db.sessions().active())

        reopen()
        assertEquals("completed", db.sessions().session(id)!!.state)
        assertNull(db.sessions().session(id)!!.activeSlot)
        assertEquals(completed, db.imports().activities().single())
        assertEquals(id, completed.id)
        assertEquals(id, completed.assetId)
        assertEquals(id, completed.summaryId)
        assertEquals(asset, db.imports().asset(id))
        assertEquals(2, SummaryCodec.decode(db.imports().summary(id).payloadJson).pointCount)
        assertArrayEquals(gpxBytes, gpx.readBytes())
        assertArrayEquals(original, backup.readBytes())
        assertTrue(PrivateTrackFiles(root, syncDirectory = {}).verify(gpx, asset.sha256, asset.byteSize))
        val track = gpx.inputStream().use { GpxImporter().parse(it, CoordinateSystem.WGS84) }.track
        assertEquals(listOf(1, 1), track.segments.map { it.points.size })
        assertEquals(listOf(120.0, 120.2), track.segments.flatMap { it.points }
            .map { it.coordinate.longitudeDeg })
        assertEquals(RecoveryInspectionStatus.ALREADY_COMPLETED, inspect().status)
        assertTrue(inspect().allowedActions.isEmpty())
    }

    @Test fun confirmedRepairPreservesOriginalAndDoesNotAdoptUnconfirmedPoint() {
        seed()
        val before = journal.readBytes()
        val row = db.sessions().session(id)!!
        assertEquals(setOf(RecoveryAction.REPAIR_TAIL), inspect().allowedActions)
        val result = repository.repairInspectedSession(receipt(), proof())
        assertArrayEquals(before, File(root, result.repair!!.preservedRelativePath!!).readBytes())
        assertEquals(1, result.repair!!.discardedFrames)
        assertEquals(row.durablePointCount, result.recovery.session.durablePointCount)
        assertEquals(row.durableSequence, result.recovery.session.durableSequence)
        assertEquals("primary", result.recovery.session.activeSlot)
        assertEquals("recoverable", result.recovery.session.state)
        assertEquals(1, result.recovery.durableEntries.size)
        assertEquals(RecoveryInspectionStatus.READY, inspect().status)
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun partialTailAfterConfirmedPointIsBackedUpAndRepaired() {
        seed()
        RandomAccessFile(journal, "rw").use { it.setLength(it.length() - 1) }
        val before = journal.readBytes()
        val result = repository.repairInspectedSession(receipt(), proof())
        assertArrayEquals(before, File(root, result.repair!!.preservedRelativePath!!).readBytes())
        assertEquals(JournalTail.PARTIAL, result.repair!!.previousTail)
        assertEquals(1L, result.recovery.session.durablePointCount)
        assertEquals(RecoveryInspectionStatus.READY, inspect().status)
    }

    @Test fun zeroPointTailRepairsToEmptyWithoutReleasingSlot() {
        seed(confirmed = false)
        val before = journal.readBytes()
        val result = repository.repairInspectedSession(receipt(), proof())
        assertArrayEquals(before, File(root, result.repair!!.preservedRelativePath!!).readBytes())
        assertEquals(0L, result.recovery.session.durablePointCount)
        assertEquals("primary", result.recovery.session.activeSlot)
        assertEquals(RecoveryInspectionStatus.ZERO_POINT, inspect().status)
        assertEquals(setOf(RecoveryAction.ABANDON_EMPTY), inspect().allowedActions)
    }

    @Test fun missingBarrierAndStaleRevisionOrHashDoNotChangeEvidence() {
        seed()
        val request = receipt()
        reject(request, "WRITER_QUIESCENCE_REQUIRED", barrier = null)
        reject(request.copy(expectedRevision = request.expectedRevision + 1), "STALE_INSPECTION")
        reject(request.copy(expectedJournalSha256 = "0".repeat(64)), "STALE_INSPECTION")
        reject(request.copy(expectedJournalSizeBytes = request.expectedJournalSizeBytes + 1), "STALE_INSPECTION")
        reject(request, "WRITER_QUIESCENCE_REQUIRED", WriterQuiescenceProof(UUID.randomUUID().toString(), request.expectedRevision))
    }

    @Test fun journalChangedSincePreviewIsNotRepaired() {
        seed()
        val request = receipt()
        SessionJournal(root, id, createIfMissing = false).append(sample(3), SampleQualityPolicy())
        reject(request, "STALE_INSPECTION")
    }

    @Test fun missingJournalIsNotRecreatedByRepair() {
        seed()
        val request = receipt()
        val row = db.sessions().session(id)
        assertTrue(journal.delete())
        assertEquals(RecoveryInspectionStatus.MISSING, inspect().status)
        assertTrue(inspect().allowedActions.isEmpty())
        assertThrows(SessionRepairRejectedException::class.java) {
            repository.repairInspectedSession(request, proof())
        }
        assertFalse(journal.exists())
        assertEquals(row, db.sessions().session(id))
    }

    @Test fun identityCollisionDoesNotRepairAnyBytes() {
        seed()
        val request = receipt()
        db.imports().insertAsset(AssetRow(id, "personal_local:gpx:$id:1",
            "tracks/imported/$id.gpx", "a".repeat(64), 1, null, 1, 1))
        assertEquals(RecoveryInspectionStatus.IDENTITY_CONFLICT, inspect().status)
        assertTrue(inspect().allowedActions.isEmpty())
        reject(request, "SESSION_ID_ALREADY_USED_BY_ACTIVITY_ASSET_OR_SUMMARY")
    }

    @Test fun damageWithinConfirmedPrefixIsNotRepairable() {
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(1), SampleQualityPolicy())
        RandomAccessFile(journal, "rw").use { it.setLength(it.length() - 1) }
        assertEquals(RecoveryInspectionStatus.CORRUPT, inspect().status)
        assertTrue(inspect().allowedActions.isEmpty())
        reject(receipt(), "DAMAGE_OVERLAPS_ROOM_CONFIRMED_PREFIX")
    }

    @Test fun databaseAheadIsNotRepairable() {
        seed()
        val row = db.sessions().session(id)!!
        assertEquals(1, db.sessions().checkpoint(id, 3, 0, 1, row.revision))
        assertEquals(RecoveryInspectionStatus.DB_AHEAD, inspect().status)
        assertTrue(inspect().allowedActions.isEmpty())
        reject(receipt(), "ROOM_CHECKPOINT_NOT_FOUND_IN_JOURNAL")
    }

    @Test fun cleanJournalDoesNotAdvertiseRepairAndIsUnchanged() {
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(1), SampleQualityPolicy())
        assertFalse(RecoveryAction.REPAIR_TAIL in inspect().allowedActions)
        reject(receipt(), "SESSION_TAIL_NOT_REPAIRABLE")
    }
}
