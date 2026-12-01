package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.CoordinateSystem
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
class PhotoDeletionTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var root: File
    private lateinit var db: ImportDatabase
    private lateinit var photos: ActivityPhotoRepository
    private lateinit var tracks: GpxRepository
    private val databaseName = "photo-delete-${UUID.randomUUID()}.db"
    private fun uuid() = UUID.randomUUID().toString()
    private fun openDb() = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java, databaseName)
        .allowMainThreadQueries().build()
    private fun bindRepositories() {
        photos = ActivityPhotoRepository(db, ActivityPhotoFiles(root, syncDirectory = {}))
        tracks = GpxRepository(db, PrivateTrackFiles(root, syncDirectory = {}))
    }
    @Before fun setup() {
        root = temp.newFolder("private")
        db = openDb()
        bindRepositories()
    }
    @After fun close() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase(databaseName)
    }
    private fun imported(): SavedActivity {
        val body = checkNotNull(javaClass.classLoader?.getResourceAsStream("normal_multitrack_multisegment.gpx"))
            .use { it.readBytes() }
        val result = tracks.importGpx(uuid(), { body.inputStream() }, "walk.gpx", CoordinateSystem.WGS84)
        return tracks.history().single { it.activity.id == result.activityId }
    }
    private fun add(activityId: String) = photos.attachPhoto(activityId, "image/jpeg") {
        byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1, 2, 3).inputStream()
    }
    private fun file(row: ActivityPhotoRow) = File(root, row.relativePath)
    private fun delete(activityId: String, row: ActivityPhotoRow) =
        photos.deletePhoto(activityId, row) as PhotoDeletionResult.Deleted

    @Test fun deletesOnlySelectedPrivateCopyAndKeepsActivityGpxOtherPhotosAndOrder() {
        val saved = imported()
        val first = add(saved.activity.id)
        val middle = add(saved.activity.id)
        val last = add(saved.activity.id)
        assertTrue(photos.savePhotoCaption(saved.activity.id, first.id, null, "first caption"))
        val survivors = photos.photosForActivity(saved.activity.id).filter { it.id != middle.id }
        val gpx = File(root, saved.asset.relativePath).readBytes()
        val source = temp.newFile("camera-original.jpg").also { it.writeBytes(file(middle).readBytes()) }
        val original = source.readBytes()
        assertEquals(PhotoDeletionResult.Deleted(middle.id, false), delete(saved.activity.id, middle))
        assertFalse(file(middle).exists())
        assertEquals(survivors, photos.photosForActivity(saved.activity.id))
        assertEquals(listOf(first.sortOrder, last.sortOrder), survivors.map { it.sortOrder })
        assertTrue(file(first).isFile)
        assertTrue(file(last).isFile)
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
        assertEquals(saved.asset, db.imports().asset(saved.asset.id))
        assertNotNull(db.imports().summaryOrNull(saved.activity.summaryId))
        assertNotNull(db.imports().receipt(saved.activity.id))
        assertArrayEquals(gpx, File(root, saved.asset.relativePath).readBytes())
        assertArrayEquals(original, source.readBytes())
    }
    @Test fun staleCaptionCannotDeleteChangedPhoto() {
        val saved = imported()
        val row = add(saved.activity.id)
        assertTrue(photos.savePhotoCaption(saved.activity.id, row.id, null, "changed"))
        assertEquals(PhotoDeletionResult.PhotoChanged, photos.deletePhoto(saved.activity.id, row))
        assertEquals("changed", db.imports().activityPhoto(row.id)!!.caption)
        assertTrue(file(row).isFile)
    }
    @Test fun staleOrderCannotDeleteReorderedPhoto() {
        val saved = imported()
        val first = add(saved.activity.id)
        val second = add(saved.activity.id)
        assertTrue(photos.reorderPhotos(saved.activity.id, listOf(first.id, second.id), listOf(second.id, first.id)))
        assertNotEquals(second.sortOrder, db.imports().activityPhoto(second.id)!!.sortOrder)
        assertEquals(PhotoDeletionResult.PhotoChanged, photos.deletePhoto(saved.activity.id, second))
        assertEquals(listOf(second.id, first.id), photos.photosForActivity(saved.activity.id).map { it.id })
        assertTrue(file(first).isFile)
        assertTrue(file(second).isFile)
    }
    @Test fun anyStorageMetadataChangeRejectsDisplayedSnapshot() {
        val saved = imported()
        val row = add(saved.activity.id)
        val changedRows = listOf(row.copy(relativePath = "external/photo.jpg"), row.copy(mimeType = "image/png"),
            row.copy(byteSize = row.byteSize + 1), row.copy(sha256 = "0".repeat(64)),
            row.copy(createdAtMs = row.createdAtMs + 1))
        for (changed in changedRows) {
            assertEquals(PhotoDeletionResult.PhotoChanged, photos.deletePhoto(saved.activity.id, changed))
            assertEquals(row, db.imports().activityPhoto(row.id))
            assertTrue(file(row).isFile)
        }
    }
    @Test fun wrongActivityIncludingForgedSnapshotCannotDeleteAnotherActivityPhoto() {
        val saved = imported()
        val duplicate = tracks.saveDuplicateAsNew(uuid(), saved.activity.id)
        val row = add(saved.activity.id)
        assertEquals(PhotoDeletionResult.PhotoNotFound, photos.deletePhoto(duplicate.activityId, row))
        assertEquals(PhotoDeletionResult.PhotoNotFound,
            photos.deletePhoto(duplicate.activityId, row.copy(activityId = duplicate.activityId)))
        assertEquals(row, db.imports().activityPhoto(row.id))
        assertTrue(file(row).isFile)
    }
    @Test fun missingActivityAndMissingPhotoHaveDistinctResults() {
        val saved = imported()
        val row = add(saved.activity.id)
        assertEquals(PhotoDeletionResult.ActivityNotFound, photos.deletePhoto(uuid(), row))
        assertEquals(PhotoDeletionResult.PhotoNotFound, photos.deletePhoto(saved.activity.id, row.copy(id = uuid())))
        delete(saved.activity.id, row)
        assertEquals(PhotoDeletionResult.PhotoNotFound, photos.deletePhoto(saved.activity.id, row))
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
    }
    @Test fun databaseFailureRollsBackIndexAndLeavesEveryFile() {
        val saved = imported()
        val row = add(saved.activity.id)
        val other = add(saved.activity.id)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER refuse_photo_delete BEFORE DELETE ON activity_photos BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        assertThrows(Exception::class.java) { photos.deletePhoto(saved.activity.id, row) }
        assertEquals(listOf(row, other), photos.photosForActivity(saved.activity.id))
        assertTrue(file(row).isFile)
        assertTrue(file(other).isFile)
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
    }
    @Test fun missingPrivatePhotoAllowsRemovingIndexWithoutPendingCleanup() {
        val saved = imported()
        val row = add(saved.activity.id)
        assertTrue(file(row).delete())
        assertFalse(delete(saved.activity.id, row).cleanupPending)
        assertNull(db.imports().activityPhoto(row.id))
    }
    @Test fun changedFileWithSameSizeIsRetainedAndReportedAsCleanupPending() {
        val saved = imported()
        val row = add(saved.activity.id)
        val changed = file(row).readBytes().also { it[it.lastIndex] = 9 }
        file(row).writeBytes(changed)
        assertTrue(delete(saved.activity.id, row).cleanupPending)
        assertNull(db.imports().activityPhoto(row.id))
        assertArrayEquals(changed, file(row).readBytes())
    }
    @Test fun externalPathIsNeverUnlinked() {
        val saved = imported()
        val row = add(saved.activity.id)
        val external = temp.newFile("external.jpg").also { it.writeBytes(file(row).readBytes()) }
        db.openHelper.writableDatabase.execSQL("UPDATE activity_photos SET relativePath=? WHERE id=?", arrayOf(external.path, row.id))
        val indexed = db.imports().activityPhoto(row.id)!!
        assertTrue(delete(saved.activity.id, indexed).cleanupPending)
        assertTrue(external.isFile)
        assertTrue(file(row).isFile)
    }
    @Test fun unsupportedMimeRetainsPrivateFile() {
        val saved = imported()
        val row = add(saved.activity.id)
        db.openHelper.writableDatabase.execSQL("UPDATE activity_photos SET mimeType='application/octet-stream' WHERE id=?", arrayOf(row.id))
        assertTrue(delete(saved.activity.id, db.imports().activityPhoto(row.id)!!).cleanupPending)
        assertTrue(file(row).isFile)
    }
    @Test fun cleanupFailureCannotRollBackCommittedIndexDeletion() {
        val saved = imported()
        val row = add(saved.activity.id)
        // An unexpected directory at the recognized private path cannot be treated as the photo.
        assertTrue(file(row).delete())
        assertTrue(file(row).mkdir())
        File(file(row), "retained.txt").writeText("other data")
        assertTrue(delete(saved.activity.id, row).cleanupPending)
        assertNull(db.imports().activityPhoto(row.id))
        assertEquals("other data", File(file(row), "retained.txt").readText())
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
    }
    @Test fun cleanupPathResolutionExceptionRetainsFileAfterCommittedDeletion() {
        val saved = imported()
        val row = add(saved.activity.id)
        val unavailableRoot = object : File(root.path) {
            override fun getCanonicalFile(): File = throw java.io.IOException("test storage unavailable")
        }
        photos = ActivityPhotoRepository(db, ActivityPhotoFiles(unavailableRoot, syncDirectory = {}))
        assertTrue(delete(saved.activity.id, row).cleanupPending)
        assertNull(db.imports().activityPhoto(row.id))
        assertTrue(file(row).isFile)
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
    }
    @Test fun crossTableReferenceAddedDuringDeleteProtectsPrivateFile() {
        val saved = imported()
        val row = add(saved.activity.id)
        val asset = uuid()
        // The second transaction must inspect all private path indexes, not just photos.
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reuse_photo AFTER DELETE ON activity_photos BEGIN
            INSERT INTO track_assets (id, contentKey, relativePath, sha256, byteSize, originalName, createdAtMs,
                verifiedAtMs, state, coordinateSystem, kind, mediaType, sourceKind)
            VALUES ('$asset', 'shared-$asset', '${row.relativePath}', '${row.sha256}', ${row.byteSize},
                NULL, 1, 1, 'ready', 'WGS84', 'imported_original_gpx', 'application/gpx+xml', 'user_import'); END""")
        assertFalse(delete(saved.activity.id, row).cleanupPending)
        assertNull(db.imports().activityPhoto(row.id))
        assertEquals(row.relativePath, db.imports().asset(asset).relativePath)
        assertTrue(file(row).isFile)
    }
    @Test fun reopeningKeepsDeletionAndSurvivingActivityPhotos() {
        val saved = imported()
        val removed = add(saved.activity.id)
        val survivor = add(saved.activity.id)
        delete(saved.activity.id, removed)
        db.close()
        db = openDb()
        bindRepositories()
        assertNull(db.imports().activityPhoto(removed.id))
        assertEquals(listOf(survivor), photos.photosForActivity(saved.activity.id))
        assertEquals(saved.activity, db.imports().activity(saved.activity.id))
        assertTrue(file(survivor).isFile)
        assertEquals(0, tracks.recover().pending)
    }
}
