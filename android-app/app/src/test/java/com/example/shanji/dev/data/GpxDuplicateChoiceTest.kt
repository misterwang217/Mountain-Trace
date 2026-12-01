package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.CoordinateSystem
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class GpxDuplicateChoiceTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: ImportDatabase
    private lateinit var files: PrivateTrackFiles
    private val clock = Clock.fixed(Instant.parse("2026-10-01T04:00:00Z"), ZoneOffset.UTC)
    private fun id() = UUID.randomUUID().toString()
    private fun fixture() = checkNotNull(javaClass.classLoader?.getResourceAsStream("missing_time.gpx"))
        .use { it.readBytes() }
    private fun repo(boundary: (CommitBoundary) -> Unit = {}) =
        GpxRepository(db, files, clock, ZoneOffset.UTC, boundary)
    private fun import(operation: String = id(), detectOnly: Boolean = false): ImportOutcome =
        repo().importGpx(operation, { fixture().inputStream() }, "walk.gpx", CoordinateSystem.WGS84,
            detectDuplicateOnly = detectOnly)

    @Before fun setup() {
        files = PrivateTrackFiles(temp.newFolder("private"), syncDirectory = {})
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After fun teardown() { db.close() }

    @Test fun duplicatePreviewDoesNotCreateActivityReceiptOrPendingAndRemovesScratch() {
        val first = import()
        val operation = id()
        var closed = false
        val input = object : java.io.ByteArrayInputStream(fixture()) {
            override fun close() { closed = true; super.close() }
        }
        val outcome = repo().importGpx(operation, { input }, "renamed.gpx", CoordinateSystem.WGS84,
            detectDuplicateOnly = true)
        assertEquals(ImportOutcome(first.activityId, true), outcome)
        assertTrue(closed)
        assertEquals(1, repo().history().size)
        assertNull(db.imports().receipt(operation))
        assertTrue(db.imports().pendingImports().isEmpty())
        assertEquals(0, repo().recover().unindexedFiles)
    }

    @Test fun nonDuplicateStillCommitsWhenDetectionEnabled() {
        val operation = id()
        assertEquals(ImportOutcome(operation, false), import(operation, detectOnly = true))
        assertEquals(operation, db.imports().receipt(operation)?.activityId)
        assertEquals(1, repo().history().size)
    }

    @Test fun saveAsNewReusesOriginalAndSummaryButNotUserFieldsOrPhotos() {
        val first = import().activityId
        assertTrue(repo().saveTitle(first, 1, "旧标题"))
        assertTrue(repo().saveNotes(first, 2, "旧备注"))
        db.openHelper.writableDatabase.execSQL(
            "UPDATE activities SET origin='phone_recording',state='archived',archivedAtMs=1 WHERE id=?",
            arrayOf(first))
        val previous = repo().history().single()
        val originalBytes = files.finalFile(previous.asset.id).readBytes()
        val photoFiles = ActivityPhotoFiles(temp.newFolder("photos"), syncDirectory = {})
        val photos = ActivityPhotoRepository(db, photoFiles, clock)
        val oldPhoto = photos.attachPhoto(first, "image/jpeg") {
            byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1).inputStream()
        }
        val operation = id()
        assertEquals(ImportOutcome(operation, false), repo().saveDuplicateAsNew(operation, first))
        val created = repo().history().single { it.activity.id == operation }
        assertEquals(previous, repo().history().single { it.activity.id == first })
        assertEquals(previous.asset, created.asset)
        assertEquals(previous.summary, created.summary)
        assertEquals(previous.activity.summaryId, created.activity.summaryId)
        assertEquals(previous.activity.dateLocal, created.activity.dateLocal)
        assertEquals(previous.activity.dateSource, created.activity.dateSource)
        assertEquals(previous.activity.timePrecision, created.activity.timePrecision)
        assertEquals(previous.activity.timezoneId, created.activity.timezoneId)
        assertEquals(previous.activity.startedAtMs, created.activity.startedAtMs)
        assertEquals(previous.activity.endedAtMs, created.activity.endedAtMs)
        assertEquals(clock.millis(), created.activity.createdAtMs)
        assertEquals(clock.millis(), created.activity.updatedAtMs)
        assertEquals(1L, created.activity.revision)
        assertEquals("gpx_import", created.activity.origin)
        assertEquals("completed", created.activity.state)
        assertNull(created.activity.archivedAtMs)
        assertNull(created.activity.title)
        assertNull(created.activity.notes)
        assertEquals(listOf(oldPhoto), photos.photosForActivity(first))
        assertTrue(photos.photosForActivity(operation).isEmpty())
        assertEquals(1, db.imports().assets().size)
        assertArrayEquals(originalBytes, files.finalFile(previous.asset.id).readBytes())
        assertEquals(0, repo().recover().unindexedFiles)
    }

    @Test fun retryIsIdempotentAndDifferentCandidateIsConflict() {
        val first = import().activityId
        val operation = id()
        repo().saveDuplicateAsNew(operation, first)
        assertEquals(ImportOutcome(operation, true), repo().saveDuplicateAsNew(operation, first))
        assertEquals("committed_duplicate", db.imports().receipt(operation)?.state)
        assertThrows(OperationConflictException::class.java) { import(operation) }
        val other = repo().importGpx(id(), {
            checkNotNull(javaClass.classLoader?.getResourceAsStream("single_point.gpx"))
        }, "other.gpx", CoordinateSystem.WGS84).activityId
        assertThrows(OperationConflictException::class.java) { repo().saveDuplicateAsNew(operation, other) }
        assertEquals(3, repo().history().size)
    }

    @Test fun ordinaryDuplicateReceiptCannotBeReusedForSaveAsNew() {
        val first = import().activityId
        assertThrows(OperationConflictException::class.java) {
            repo().saveDuplicateAsNew(first, first)
        }
        val duplicateOperation = id()
        import(duplicateOperation)
        assertThrows(OperationConflictException::class.java) {
            repo().saveDuplicateAsNew(duplicateOperation, first)
        }
        assertEquals(first, db.imports().receipt(duplicateOperation)?.activityId)
        assertEquals(1, repo().history().size)
    }

    @Test fun missingAndDamagedOriginalCanBePreviewedButCannotBeSavedAsNew() {
        val first = import().activityId
        val before = repo().history().single()
        val original = files.finalFile(before.asset.id)
        assertTrue(original.delete())
        assertEquals(ImportOutcome(first, true), import(detectOnly = true))
        val missingOperation = id()
        assertThrows(IntegrityException::class.java) { repo().saveDuplicateAsNew(missingOperation, first) }
        assertNull(db.imports().receipt(missingOperation))
        original.writeText("broken synthetic original")
        assertEquals(ImportOutcome(first, true), import(detectOnly = true))
        val corruptOperation = id()
        assertThrows(IntegrityException::class.java) { repo().saveDuplicateAsNew(corruptOperation, first) }
        assertNull(db.imports().receipt(corruptOperation))
        assertEquals(before.activity, repo().history().single().activity)
        assertEquals(before.summary, repo().history().single().summary)
        assertEquals("broken synthetic original", original.readText())
    }

    @Test fun mismatchedSummaryRejectsNewActivityWithoutReplacingOriginal() {
        val first = import().activityId
        val saved = repo().history().single()
        val before = files.finalFile(saved.asset.id).readBytes()
        db.openHelper.writableDatabase.execSQL(
            "UPDATE track_summaries SET payloadJson=? WHERE id=?",
            arrayOf(db.imports().summary(saved.activity.summaryId).payloadJson.replace(saved.asset.sha256, "0".repeat(64)),
                saved.activity.summaryId))
        val operation = id()
        assertThrows(IntegrityException::class.java) { repo().saveDuplicateAsNew(operation, first) }
        assertNull(db.imports().receipt(operation))
        assertEquals(1, db.imports().activities().size)
        assertArrayEquals(before, files.finalFile(saved.asset.id).readBytes())
    }

    @Test fun transactionFailureRollsBackActivityAndReceiptWithoutTouchingOldData() {
        val first = import().activityId
        val before = repo().history().single()
        val originalBytes = files.finalFile(before.asset.id).readBytes()
        val operation = id()
        assertThrows(IllegalStateException::class.java) {
            repo { if (it == CommitBoundary.ROWS_INSERTED) error("INJECTED_DUPLICATE_FAILURE") }
                .saveDuplicateAsNew(operation, first)
        }
        assertEquals(listOf(before), repo().history())
        assertNull(db.imports().receipt(operation))
        assertTrue(db.imports().pendingImports().isEmpty())
        assertArrayEquals(originalBytes, files.finalFile(before.asset.id).readBytes())
        assertEquals(ImportOutcome(operation, false), repo().saveDuplicateAsNew(operation, first))
        assertEquals(2, repo().history().size)
    }
}
