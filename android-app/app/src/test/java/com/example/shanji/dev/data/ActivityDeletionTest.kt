package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.*
import java.io.File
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
class ActivityDeletionTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var root: File
    private lateinit var db: ImportDatabase
    private lateinit var files: PrivateTrackFiles
    private lateinit var repo: GpxRepository
    private val databaseName = "deletion-${UUID.randomUUID()}.db"
    private fun openDb() = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java, databaseName)
        .allowMainThreadQueries().build()
    @Before fun setup() {
        root = temp.newFolder("private")
        db = openDb()
        files = PrivateTrackFiles(root, syncDirectory = {})
        repo = GpxRepository(db, files)
    }
    @After fun close() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase(databaseName)
    }
    private fun uuid() = UUID.randomUUID().toString()
    private fun bytes() = checkNotNull(javaClass.classLoader?.getResourceAsStream("normal_multitrack_multisegment.gpx"))
        .use { it.readBytes() }
    private fun imported(): SavedActivity {
        repo.importGpx(uuid(), { bytes().inputStream() }, "walk.gpx", CoordinateSystem.WGS84)
        return repo.history().single()
    }
    private fun deleted(id: String, revision: Long = 1): ActivityDeletionResult.Deleted =
        repo.deleteActivity(id, revision) as ActivityDeletionResult.Deleted
    private fun photo(activityId: String): ActivityPhotoRow {
        val id = uuid()
        val body = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1, 2, 3)
        val stored = ActivityPhotoFiles(root, syncDirectory = {}).copyAndPublish(id, "image/jpeg") { body.inputStream() }
        return ActivityPhotoRow(id, activityId, stored.relativePath, stored.mimeType, stored.byteSize, stored.sha256, 1)
            .also { db.imports().insertActivityPhoto(it) }
    }
    private fun session(saved: SavedActivity, state: String = "completed", slot: String? = null): ActiveSessionRow {
        val id = saved.activity.id
        return ActiveSessionRow(id, slot, state, "sessions/$id/track.journal", null,
            saved.asset.id, saved.asset.relativePath, 1, 1, 1, 1, 1, 0, SESSION_JOURNAL_VERSION,
            null, null, 1, 1, 1)
    }
    private fun recorded(saved: SavedActivity): SavedActivity {
        val id = saved.asset.id
        val destination = File(root, "tracks/recorded/$id.gpx")
        destination.parentFile.mkdirs()
        check(files.finalFile(id).renameTo(destination))
        db.runInTransaction {
            db.imports().deleteActivityReceipts(saved.activity.id)
            check(db.imports().deleteCompletedActivity(saved.activity.id, 1) == 1)
            db.imports().insertSummary(db.imports().summary(saved.activity.summaryId).copy(id = id))
            db.imports().deleteSummary(saved.activity.summaryId)
            db.openHelper.writableDatabase.execSQL("UPDATE track_assets SET kind='recorded_final_gpx', sourceKind='device_gps', relativePath=? WHERE id=?",
                arrayOf("tracks/recorded/$id.gpx", id))
            db.imports().insertActivity(saved.activity.copy(id = id, summaryId = id, origin = "gps_recording"))
            db.imports().insertReceipt(ReceiptRow(id, saved.asset.contentKey, id, 1))
        }
        return repo.history().single()
    }

    @Test fun deletesOnlySelectedImportRowsAndPrivateCopies() {
        val saved = imported()
        val photo = photo(saved.activity.id)
        val source = temp.newFile("user-original.gpx").also { it.writeBytes(bytes()) }
        assertFalse(deleted(saved.activity.id).cleanupPending)
        assertTrue(repo.history().isEmpty())
        assertTrue(db.imports().assets().isEmpty())
        assertNull(db.imports().summaryOrNull(saved.activity.summaryId))
        assertNull(db.imports().receipt(saved.activity.id))
        assertTrue(db.imports().activityPhotos(saved.activity.id).isEmpty())
        assertFalse(files.finalFile(saved.asset.id).exists())
        assertFalse(File(root, photo.relativePath).exists())
        assertArrayEquals(bytes(), source.readBytes())
        assertEquals(ActivityDeletionResult.ActivityNotFound, repo.deleteActivity(saved.activity.id, 1))
    }
    @Test fun sharedDuplicateKeepsAssetSummaryOtherActivityAndPhotos() {
        val saved = imported()
        val duplicate = repo.saveDuplicateAsNew(uuid(), saved.activity.id)
        val other = db.imports().activity(duplicate.activityId)
        val retained = photo(other.id)
        val removed = photo(saved.activity.id)
        assertFalse(deleted(saved.activity.id).cleanupPending)
        assertEquals(other, repo.history().single().activity)
        assertEquals(saved.asset, db.imports().asset(saved.asset.id))
        assertNotNull(db.imports().summaryOrNull(saved.activity.summaryId))
        assertNotNull(db.imports().receipt(other.id))
        assertTrue(File(root, retained.relativePath).isFile)
        assertFalse(File(root, removed.relativePath).exists())
        assertArrayEquals(bytes(), files.finalFile(saved.asset.id).readBytes())
        deleted(other.id)
        assertTrue(db.imports().assets().isEmpty())
        assertFalse(File(root, retained.relativePath).exists())
    }
    @Test fun staleRevisionPreservesAllRowsAndFiles() {
        val saved = imported()
        val photo = photo(saved.activity.id)
        assertTrue(repo.saveNotes(saved.activity.id, 1, "changed"))
        assertEquals(ActivityDeletionResult.ActivityChanged, repo.deleteActivity(saved.activity.id, 1))
        assertEquals("changed", repo.history().single().activity.notes)
        assertTrue(File(root, photo.relativePath).isFile)
        assertTrue(files.finalFile(saved.asset.id).isFile)
        assertNull(db.imports().activityOrNull(uuid()))
        assertEquals(ActivityDeletionResult.ActivityNotFound, repo.deleteActivity(uuid(), 1))
    }
    @Test fun missingOriginalStillAllowsExplicitDeletionAndReimport() {
        val saved = imported()
        assertTrue(files.finalFile(saved.asset.id).delete())
        assertFalse(deleted(saved.activity.id).cleanupPending)
        val again = repo.importGpx(uuid(), { bytes().inputStream() }, "walk.gpx", CoordinateSystem.WGS84)
        assertFalse(again.duplicate)
        assertNotEquals(saved.activity.id, again.activityId)
        assertEquals(1, repo.history().size)
        assertEquals(0, repo.recover().pending)
    }
    @Test fun corruptOriginalIsRetainedAfterListDeletion() {
        val saved = imported()
        files.finalFile(saved.asset.id).writeText("unexpected different content")
        assertTrue(deleted(saved.activity.id).cleanupPending)
        assertTrue(repo.history().isEmpty())
        assertEquals("unexpected different content", files.finalFile(saved.asset.id).readText())
    }
    @Test fun completedRecordingSessionRemovedAndCannotReappearOnRecovery() {
        val saved = recorded(imported())
        val row = session(saved)
        db.sessions().insert(row)
        val routes = PersonalRouteRepository(db)
        val route = routes.importValidatedGpx(bytes(), "Retained personal route")
        db.runInTransaction {
            routes.captureInTransaction(row.id, route.id, route.revision)
            routes.captureInTransaction("other-session", route.id, route.revision)
        }
        val journal = File(root, row.journalRelativePath)
        journal.parentFile.mkdirs(); journal.writeText("private diagnostic")
        assertTrue(deleted(saved.activity.id).cleanupPending)
        assertNull(db.sessions().session(row.id))
        assertNull(routes.snapshot(row.id))
        assertArrayEquals(bytes(), routes.snapshot("other-session")!!.gpxBytes)
        assertNotNull(routes.get(route.id))
        assertEquals(0, RecordedSessionFinalizer(db, root, syncDirectory = {}).recoverFinalizations().pending)
        assertEquals(0, repo.recover().pending)
        assertTrue(repo.history().isEmpty())
        assertEquals("private diagnostic", journal.readText())
        assertThrows(ActiveSessionConflictException::class.java) {
            RecordedSessionFinalizer(db, root, syncDirectory = {}).complete(row.id, row.revision)
        }
    }
    @Test fun sharedCompletedRecordingKeepsOtherActivityAsset() {
        val saved = recorded(imported())
        // Shared immutable GPX references can also arrive through archive restore.
        val other = saved.activity.copy(id = uuid(), origin = "gpx_import")
        db.imports().insertActivity(other)
        db.sessions().insert(session(saved))
        assertTrue(deleted(saved.activity.id).cleanupPending)
        assertNull(db.sessions().session(saved.activity.id))
        assertEquals(other, repo.history().single().activity)
        assertTrue(files.storedFile(saved.asset)!!.isFile)
    }
    @Test fun activeOrFinalizingRelatedSessionBlocksDeletion() {
        for (state in listOf("recording", "paused", "recoverable", "finalizing")) {
            val saved = imported()
            val row = session(saved, state, "primary")
            db.sessions().insert(row)
            assertEquals(ActivityDeletionResult.ActivityInUse, repo.deleteActivity(saved.activity.id, 1))
            assertEquals(saved.activity, repo.history().single().activity)
            assertEquals(row, db.sessions().session(row.id))
            db.openHelper.writableDatabase.execSQL("DELETE FROM active_sessions")
            deleted(saved.activity.id)
        }
    }
    @Test fun incompleteActivityBlocksDeletion() {
        val saved = imported()
        db.openHelper.writableDatabase.execSQL("UPDATE activities SET state='draft' WHERE id=?", arrayOf(saved.activity.id))
        assertEquals(ActivityDeletionResult.ActivityInUse, repo.deleteActivity(saved.activity.id, 1))
        assertTrue(files.finalFile(saved.asset.id).isFile)
    }
    @Test fun pendingReferenceBlocksDeletion() {
        val saved = imported()
        val a = saved.activity
        db.imports().insertPending(PendingRow(uuid(), saved.asset.id, saved.asset.contentKey, saved.asset.sha256,
            saved.asset.byteSize, null, db.imports().summary(a.summaryId).payloadJson, a.dateLocal,
            a.dateSource, a.timePrecision, a.timezoneId, a.startedAtMs, a.endedAtMs, 1))
        assertEquals(ActivityDeletionResult.ActivityInUse, repo.deleteActivity(a.id, 1))
        assertEquals(a, repo.history().single().activity)
    }
    @Test fun databaseFailureRollsBackPhotosReceiptsSessionAndActivity() {
        val saved = recorded(imported())
        val photo = photo(saved.activity.id)
        val row = session(saved)
        db.sessions().insert(row)
        val routes = PersonalRouteRepository(db)
        val route = routes.importValidatedGpx(bytes(), "Retained personal route")
        db.runInTransaction { routes.captureInTransaction(row.id, route.id, route.revision) }
        // Session deletion follows snapshot deletion: failure must restore both private copies and all rows.
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER refuse_delete BEFORE DELETE ON active_sessions BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        assertThrows(Exception::class.java) { repo.deleteActivity(saved.activity.id, 1) }
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
        assertNotNull(db.imports().receipt(saved.activity.id))
        assertEquals(listOf(photo), db.imports().activityPhotos(saved.activity.id))
        assertEquals(row, db.sessions().session(row.id))
        assertArrayEquals(bytes(), routes.snapshot(row.id)!!.gpxBytes)
        assertNotNull(routes.get(route.id))
        assertTrue(File(root, photo.relativePath).isFile)
        assertTrue(files.storedFile(saved.asset)!!.isFile)
    }
    @Test fun realFinalizedRecordingDeletionSurvivesReopenWithoutRecoveryResurrection() {
        val id = uuid()
        val sessions = ActiveSessionRepository(db, root, syncDirectory = {})
        var row = sessions.beginRecording(id, sessions.start(id).revision)
        for (sequence in 1L..3L) {
            val time = 1_790_000_000_000 + sequence * 1000
            val point = RecordedSample(id, sequence, 0, 30.0, 120.0 + sequence / 10_000.0,
                time, sequence * 1_000_000_000, "gps", 5.0, 100.0, null, time + 50)
            assertEquals(SampleDecisionStatus.ACCEPTED,
                sessions.appendCheckpoint(id, row.revision, point, SampleQualityPolicy()).status)
            row = db.sessions().session(id)!!
        }
        val finalizer = RecordedSessionFinalizer(db, root, syncDirectory = {})
        val activity = finalizer.complete(id, row.revision)
        val asset = db.imports().asset(id)
        assertEquals("recorded_final_gpx", asset.kind)
        assertEquals("device_gps", asset.sourceKind)
        assertTrue(File(root, asset.relativePath).isFile)
        assertTrue(deleted(activity.id).cleanupPending)
        assertFalse(File(root, asset.relativePath).exists())
        db.close()
        db = openDb()
        repo = GpxRepository(db, files)
        assertNull(db.sessions().session(id))
        assertTrue(repo.history().isEmpty())
        assertEquals(0, repo.recover().pending)
        assertEquals(FinalizationRecoveryReport(0, 0),
            RecordedSessionFinalizer(db, root, syncDirectory = {}).recoverFinalizations())
        assertThrows(ActiveSessionConflictException::class.java) {
            RecordedSessionFinalizer(db, root, syncDirectory = {}).complete(id, row.revision)
        }
    }
    @Test fun symlinkPrivateDirectoryCannotDeleteExternalOriginal() {
        val saved = imported()
        val outside = temp.newFolder("external")
        val target = File(outside, "${saved.asset.id}.gpx")
        check(files.finalFile(saved.asset.id).renameTo(target))
        val directory = File(root, "tracks/imported")
        check(directory.delete())
        try {
            java.nio.file.Files.createSymbolicLink(directory.toPath(), outside.toPath())
        } catch (failure: Exception) {
            Assume.assumeNoException("Host does not permit symbolic links", failure)
        }
        assertTrue(deleted(saved.activity.id).cleanupPending)
        assertArrayEquals(bytes(), target.readBytes())
    }
    @Test fun unrecognizedAssetPathIsNeverDeleted() {
        val saved = imported()
        val outside = temp.newFile("unrelated.gpx").also { it.writeBytes(bytes()) }
        db.openHelper.writableDatabase.execSQL("UPDATE track_assets SET relativePath=? WHERE id=?", arrayOf(outside.path, saved.asset.id))
        assertTrue(deleted(saved.activity.id).cleanupPending)
        assertArrayEquals(bytes(), outside.readBytes())
        assertTrue(files.finalFile(saved.asset.id).isFile)
    }
}
