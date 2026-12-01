package com.example.shanji.dev.data

import androidx.room.Room
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PhotoMetadataRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var repo: ActivityPhotoRepository
    private lateinit var activityId: String
    private val png = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10, 1)

    @Before fun setup() {
        root = temp.newFolder("photos")
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java)
            .allowMainThreadQueries().build()
        db.openHelper.writableDatabase
        repo = ActivityPhotoRepository(db, ActivityPhotoFiles(root, syncDirectory = {}))
        activityId = seedActivity()
    }
    @After fun teardown() { db.close() }

    private fun seedActivity(): String {
        val asset = UUID.randomUUID().toString()
        val summary = UUID.randomUUID().toString()
        val activity = UUID.randomUUID().toString()
        db.imports().insertAsset(AssetRow(asset, "key:$asset", "tracks/imported/$asset.gpx", "a".repeat(64), 1, null, 1, 1))
        db.imports().insertSummary(SummaryRow(summary, asset, "{}", 1))
        db.imports().insertActivity(ActivityRow(activity, asset, summary, "2026-10-01", "manual", "date", null, null, null, 1, 1))
        return activity
    }
    private fun attach() = repo.attachPhoto(activityId, "image/png") { png.inputStream() }

    @Test fun replacingCoverKeepsOriginalBytesAndOrderAcrossRepositoryReopen() {
        val first = attach()
        val second = attach()
        assertTrue(repo.savePhotoCaption(activityId, first.id, null, "旧封面"))
        val firstCover = repo.attachCoverPhoto(activityId, "image/png") { (png + byteArrayOf(2)).inputStream() }
        val secondCover = repo.attachCoverPhoto(activityId, "image/png") { (png + byteArrayOf(3)).inputStream() }
        val reopened = ActivityPhotoRepository(db, ActivityPhotoFiles(root, syncDirectory = {}))
        val rows = reopened.photosForActivity(activityId)
        assertEquals(listOf(secondCover.id, firstCover.id, first.id, second.id), rows.map { it.id })
        assertEquals("旧封面", rows[2].caption)
        assertEquals(listOf(0L, 1L, 2L, 3L), rows.map { it.sortOrder })
        assertArrayEquals(png, reopened.verifiedPhotoFile(first.id)!!.readBytes())
        assertArrayEquals(png + byteArrayOf(3), reopened.verifiedPhotoFile(secondCover.id)!!.readBytes())
    }

    @Test fun failedCoverInsertRollsBackOrderAndPreservesOldPhotoFiles() {
        repo.attachCoverPhoto(activityId, "image/png") { png.inputStream() }
        attach()
        val before = repo.photosForActivity(activityId)
        val directory = File(root, "activity-photos")
        val existingFiles = directory.list()!!.toSet()
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_cover_insert
            BEFORE INSERT ON activity_photos
            BEGIN SELECT RAISE(ABORT, 'fixture cover insert failure'); END""")
        assertThrows(android.database.sqlite.SQLiteException::class.java) {
            repo.attachCoverPhoto(activityId, "image/png") { png.inputStream() }
        }
        assertEquals(before, repo.photosForActivity(activityId))
        assertEquals(existingFiles, directory.list()!!.toSet())
        before.forEach { assertArrayEquals(png, repo.verifiedPhotoFile(it.id)!!.readBytes()) }
    }

    @Test fun galleryUsesStoredOrderAndCaptionWithoutChangingRowsOrFiles() {
        val first = attach(); val second = attach(); val third = attach()
        assertTrue(repo.savePhotoCaption(activityId, second.id, null, "内环补水"))
        val original = listOf(first.id, second.id, third.id)
        val order = listOf(third.id, second.id, first.id)
        assertTrue(repo.reorderPhotos(activityId, original, order))
        val reopenedRepository = ActivityPhotoRepository(db, ActivityPhotoFiles(root))
        val rows = reopenedRepository.photosForActivity(activityId)
        val beforeActivity = db.imports().activity(activityId)
        val beforeBytes = rows.associate { it.id to checkNotNull(repo.verifiedPhotoFile(it.id)).readBytes() }
        val position = checkNotNull(com.example.shanji.dev.ui.photoViewerPosition(rows.map { it.id }, second.id))
        assertEquals(2, position.number); assertEquals(3, position.total)
        assertEquals(third.id, position.previousId); assertEquals(first.id, position.nextId)
        assertEquals("内环补水", rows.single { it.id == second.id }.caption)
        assertNull(com.example.shanji.dev.ui.photoViewerPosition(
            reopenedRepository.photosForActivity(seedActivity()).map { it.id }, second.id))
        assertEquals(rows, reopenedRepository.photosForActivity(activityId))
        assertEquals(beforeActivity, db.imports().activity(activityId))
        rows.forEach { assertArrayEquals(beforeBytes[it.id], checkNotNull(repo.verifiedPhotoFile(it.id)).readBytes()) }
    }

    @Test fun failedPhotoIndexInsertRemovesOnlyNewPublication() {
        val existing = attach()
        assertTrue(repo.savePhotoCaption(activityId, existing.id, null, "旧照片说明"))
        val before = repo.photosForActivity(activityId)
        val directory = File(root, "activity-photos")
        val oldFiles = directory.list()!!.toSet()
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_photo_insert
            BEFORE INSERT ON activity_photos
            BEGIN SELECT RAISE(ABORT, 'fixture insert failure'); END""")
        assertThrows(android.database.sqlite.SQLiteException::class.java) { attach() }
        assertEquals(before, repo.photosForActivity(activityId))
        assertEquals(oldFiles, directory.list()!!.toSet())
        assertArrayEquals(png, checkNotNull(repo.verifiedPhotoFile(existing.id)).readBytes())
    }

    @Test fun photoPublicationCannotReplaceAnExistingOriginal() {
        val existing = attach()
        val oldFiles = File(root, "activity-photos").list()!!.toSet()
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) {
            ActivityPhotoFiles(root, syncDirectory = {}).copyAndPublish(existing.id, "image/png") {
                (png + byteArrayOf(42)).inputStream()
            }
        }
        assertEquals(listOf(existing), repo.photosForActivity(activityId))
        assertEquals(oldFiles, File(root, "activity-photos").list()!!.toSet())
        assertArrayEquals(png, checkNotNull(repo.verifiedPhotoFile(existing.id)).readBytes())
    }

    @Test fun failedDirectorySyncAfterPublicationRollsBackNewPhotoOnly() {
        val existing = attach()
        val directory = File(root, "activity-photos")
        val oldFiles = directory.list()!!.toSet()
        val failingFiles = ActivityPhotoFiles(root, syncDirectory = {
            if (directory.listFiles().orEmpty().count { it.extension == "png" } > 1) {
                throw java.io.IOException("fixture publication sync failure")
            }
        })
        val failingRepo = ActivityPhotoRepository(db, failingFiles)
        assertThrows(java.io.IOException::class.java) {
            failingRepo.attachPhoto(activityId, "image/png") { png.inputStream() }
        }
        assertEquals(listOf(existing), repo.photosForActivity(activityId))
        assertEquals(oldFiles, directory.list()!!.toSet())
        assertArrayEquals(png, checkNotNull(repo.verifiedPhotoFile(existing.id)).readBytes())
    }

    @Test fun captionPersistsAndStaleCasCannotOverwriteIt() {
        val photo = attach()
        val activityBefore = db.imports().activity(activityId)
        assertTrue(repo.savePhotoCaption(activityId, photo.id, null, "山顶"))
        assertEquals("山顶", ActivityPhotoRepository(db, ActivityPhotoFiles(root)).photosForActivity(activityId).single().caption)
        assertFalse(repo.savePhotoCaption(activityId, photo.id, null, "过期编辑"))
        assertEquals("山顶", db.imports().activityPhoto(photo.id)!!.caption)
        assertEquals(activityBefore, db.imports().activity(activityId))
    }

    @Test fun captionLengthBlankAndOwnershipAreChecked() {
        val photo = attach()
        assertFalse(repo.savePhotoCaption(seedActivity(), photo.id, null, "另一活动"))
        assertThrows(IllegalArgumentException::class.java) {
            repo.savePhotoCaption(activityId, photo.id, null, "字".repeat(501))
        }
        assertTrue(repo.savePhotoCaption(activityId, photo.id, null, "字".repeat(500)))
        assertTrue(repo.savePhotoCaption(activityId, photo.id, "字".repeat(500), " \n "))
        assertNull(db.imports().activityPhoto(photo.id)!!.caption)
    }

    @Test fun reorderPersistsExactOrderAndAppendsNewPhotoAfterIt() {
        val first = attach()
        val second = attach()
        val original = listOf(first.id, second.id)
        assertTrue(repo.reorderPhotos(activityId, original, original.reversed()))
        assertEquals(original.reversed(), repo.photosForActivity(activityId).map { it.id })
        assertFalse(repo.reorderPhotos(activityId, original, original))
        val third = attach()
        assertEquals(listOf(second.id, first.id, third.id), repo.photosForActivity(activityId).map { it.id })
    }

    @Test fun incompleteDuplicateAndCrossActivityOrderCannotPartiallyWrite() {
        val first = attach()
        val second = attach()
        val original = listOf(first.id, second.id)
        val snapshot = repo.photosForActivity(activityId)
        assertFalse(repo.reorderPhotos(activityId, original, listOf(first.id)))
        assertFalse(repo.reorderPhotos(activityId, original, listOf(first.id, first.id)))
        assertFalse(repo.reorderPhotos(activityId, listOf(first.id, first.id), original))
        assertFalse(repo.reorderPhotos(seedActivity(), original, original.reversed()))
        assertEquals(snapshot, repo.photosForActivity(activityId))
    }

    @Test fun failedSecondOrderUpdateRollsBackTheWholeReorder() {
        val first = attach()
        val second = attach()
        val original = listOf(first.id, second.id)
        val snapshot = repo.photosForActivity(activityId)
        // The reversed order updates second first, then this fixture rejects first's update.
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_second_order_update
            BEFORE UPDATE OF sortOrder ON activity_photos
            WHEN OLD.id = '${first.id}'
            BEGIN SELECT RAISE(ABORT, 'fixture order failure'); END""")
        assertThrows(android.database.sqlite.SQLiteException::class.java) {
            repo.reorderPhotos(activityId, original, original.reversed())
        }
        assertEquals(snapshot, repo.photosForActivity(activityId))
    }

    @Test fun metadataDoesNotChangeOriginalBytesAndMissingOriginalKeepsCaption() {
        val photo = attach()
        val file = File(root, photo.relativePath)
        val bytes = file.readBytes()
        assertTrue(repo.savePhotoCaption(activityId, photo.id, null, "保留说明"))
        assertTrue(repo.reorderPhotos(activityId, listOf(photo.id), listOf(photo.id)))
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(photo.sha256, db.imports().activityPhoto(photo.id)!!.sha256)
        assertTrue(file.delete()) // Only this test's private fixture file.
        assertNull(repo.verifiedPhotoFile(photo.id))
        assertEquals("保留说明", repo.photosForActivity(activityId).single().caption)
    }

    @Test fun sortOverflowIsRejectedBeforePublishingAnyNewFile() {
        val photo = attach()
        db.imports().updatePhotoOrder(activityId, photo.id, Long.MAX_VALUE)
        val before = File(root, "activity-photos").list()!!.toSet()
        assertThrows(ArithmeticException::class.java) { attach() }
        assertEquals(before, File(root, "activity-photos").list()!!.toSet())
        assertEquals(1, repo.photosForActivity(activityId).size)
    }

    @Test fun frozenV3PhotoTableMigrationPreservesOldPhotoAndAddsDefaults() {
        val sql = db.openHelper.writableDatabase
        val schemaPath = "schemas/com.example.shanji.dev.data.ImportDatabase/3.json"
        val schemaFile = listOf(File(schemaPath), File("app", schemaPath)).firstOrNull { it.isFile }
            ?: error("Frozen v3 schema not found from ${File(".").absolutePath}")
        val entities = JSONObject(schemaFile.readText()).getJSONObject("database").getJSONArray("entities")
        val photoEntity = (0 until entities.length()).map { entities.getJSONObject(it) }
            .single { it.getString("tableName") == "activity_photos" }
        sql.execSQL("DROP TABLE activity_photos")
        sql.execSQL(photoEntity.getString("createSql").replace("\${TABLE_NAME}", "activity_photos"))
        sql.execSQL("INSERT INTO activity_photos (id, activityId, relativePath, mimeType, byteSize, sha256, createdAtMs) VALUES (?, ?, ?, ?, ?, ?, ?)",
            arrayOf("old-photo", activityId, "activity-photos/old.png", "image/png", 9L, "a".repeat(64), 42L))
        ImportDatabase.MIGRATION_3_4.migrate(sql)
        val restored = db.imports().activityPhoto("old-photo")!!
        assertNull(restored.caption)
        assertEquals(0L, restored.sortOrder)
        assertEquals(42L, restored.createdAtMs)
        assertEquals("activity-photos/old.png", restored.relativePath)
        assertEquals(9L, restored.byteSize)
        sql.query("PRAGMA table_info(activity_photos)").use { cursor ->
            val columns = mutableMapOf<String, Pair<Int, String?>>()
            while (cursor.moveToNext()) columns[cursor.getString(cursor.getColumnIndexOrThrow("name"))] =
                cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) to cursor.getString(cursor.getColumnIndexOrThrow("dflt_value"))
            assertEquals(0 to null, columns["caption"])
            assertEquals(1 to "0", columns["sortOrder"])
        }
    }
}
