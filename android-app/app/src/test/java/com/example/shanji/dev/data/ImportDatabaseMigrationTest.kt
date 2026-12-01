package com.example.shanji.dev.data

import android.database.Cursor
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Builds legacy files only from frozen schemas, then runs real Room validation and reopen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ImportDatabaseMigrationTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun frozenV1ToV5() = migrateAndReopen(1)
    @Test fun frozenV2ToV5() = migrateAndReopen(2)
    @Test fun frozenV3ToV5() = migrateAndReopen(3)
    @Test fun frozenV4ToV5() = migrateAndReopen(4)
    @Test fun v1LateFailureRollsBack() = migrateAndReopen(1, Fault.THROW_AFTER_MIGRATION)
    @Test fun v2LateFailureRollsBack() = migrateAndReopen(2, Fault.THROW_AFTER_MIGRATION)
    @Test fun v3LateFailureRollsBack() = migrateAndReopen(3, Fault.THROW_AFTER_MIGRATION)
    @Test fun validationFailureRollsBack() = migrateAndReopen(3, Fault.INVALID_RESULT)
    @Test fun missingPathPreservesOldDb() = migrateAndReopen(2, Fault.MISSING_PATH)

    private enum class Fault { NONE, THROW_AFTER_MIGRATION, INVALID_RESULT, MISSING_PATH }
    private class InjectedMigrationFailure : IllegalStateException("fixture late migration failure")

    private fun migrateAndReopen(fromVersion: Int, fault: Fault = Fault.NONE) {
        val context = RuntimeEnvironment.getApplication()
        val name = "m-${UUID.randomUUID()}.db"
        val path = context.getDatabasePath(name)
        assertTrue(path.parentFile!!.mkdirs() || path.parentFile!!.isDirectory)
        val schema = readFrozenSchema(fromVersion).getJSONObject("database")
        assertEquals(fromVersion, schema.getInt("version"))
        val tables = mutableListOf<String>()
        val root = temp.newFolder("private")
        val photoFiles = ActivityPhotoFiles(root, syncDirectory = {})
        val oldPhotoId = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val secondOldPhotoId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        val png = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10, 1)
        val oldPhoto = if (fromVersion >= 3) photoFiles.copyAndPublish(oldPhotoId, "image/png") { png.inputStream() } else null
        val secondOldPhoto = if (fromVersion >= 3) photoFiles.copyAndPublish(secondOldPhotoId, "image/png") { (png + byteArrayOf(2)).inputStream() } else null
        var room: ImportDatabase? = null
        var beforeCatalog = emptyList<List<String?>>()
        var fixtureCreated = false
        try {
            val legacyHelper = FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                    .callback(object : SupportSQLiteOpenHelper.Callback(fromVersion) {
                        override fun onCreate(old: SupportSQLiteDatabase) {
                            check(!fixtureCreated) { "Legacy database must not be recreated after failure" }
                            fixtureCreated = true
                            val entities = schema.getJSONArray("entities")
                            for (index in 0 until entities.length()) {
                                val entity = entities.getJSONObject(index)
                                val table = entity.getString("tableName")
                                tables += table
                                old.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                                val indices = entity.getJSONArray("indices")
                                for (i in 0 until indices.length()) {
                                    old.execSQL(indices.getJSONObject(i).getString("createSql")
                                        .replace("\${TABLE_NAME}", table))
                                }
                            }
                            val setup = schema.getJSONArray("setupQueries")
                            for (i in 0 until setup.length()) old.execSQL(setup.getString(i))
                            seedLegacy(old, fromVersion)
                            if (oldPhoto != null) {
                                old.execSQL("INSERT INTO activity_photos(id,activityId,relativePath,mimeType,byteSize,sha256,createdAtMs) VALUES (?, ?, ?, ?, ?, ?, ?)", arrayOf<Any?>(
                                    oldPhotoId, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", oldPhoto.relativePath,
                                    oldPhoto.mimeType, oldPhoto.byteSize, oldPhoto.sha256, 700L))
                                old.execSQL("INSERT INTO activity_photos(id,activityId,relativePath,mimeType,byteSize,sha256,createdAtMs) VALUES (?, ?, ?, ?, ?, ?, ?)", arrayOf<Any?>(
                                    secondOldPhotoId, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", secondOldPhoto!!.relativePath,
                                    secondOldPhoto.mimeType, secondOldPhoto.byteSize, secondOldPhoto.sha256, 700L))
                            }
                        }

                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                            error("Legacy fixture must only create its frozen version")
                        }
                    }).build())
            legacyHelper.setWriteAheadLoggingEnabled(true) // Match Room's existing on-disk database mode.
            val before = legacyHelper.use { helper ->
                val old = helper.writableDatabase
                assertEquals(fromVersion, old.version)
                old.query("PRAGMA journal_mode").use {
                    assertTrue(it.moveToFirst())
                    assertEquals("wal", it.getString(0).lowercase())
                }
                old.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(schema.getString("identityHash"), it.getString(0))
                }
                beforeCatalog = catalog(old)
                snapshot(tables) { old.query(it) }
            }
            assertEquals(minOf(fromVersion + 4, 7), tables.size)
            assertEquals(fromVersion >= 3, tables.contains("activity_photos"))
            fun open() = Room.databaseBuilder(context, ImportDatabase::class.java, name)
                .addMigrations(ImportDatabase.MIGRATION_1_2, ImportDatabase.MIGRATION_2_3,
                    ImportDatabase.MIGRATION_3_4, ImportDatabase.MIGRATION_4_5).allowMainThreadQueries().build()
            if (fault != Fault.NONE) {
                var faultReached = false
                val lastMigration = object : Migration(3, 4) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        ImportDatabase.MIGRATION_3_4.migrate(db)
                        // Deliberately change old rows too: every change must roll back with the schema.
                        db.execSQL("UPDATE activities SET notes='fixture uncommitted notes'")
                        db.execSQL("DELETE FROM pending_imports")
                        db.execSQL("UPDATE active_sessions SET durableSequence=999, durablePointCount=999")
                        faultReached = true
                        if (fault == Fault.THROW_AFTER_MIGRATION) throw InjectedMigrationFailure()
                        db.execSQL("DROP INDEX index_activity_photos_relativePath")
                    }
                }
                val migrations = if (fault == Fault.MISSING_PATH) arrayOf(ImportDatabase.MIGRATION_1_2,
                    ImportDatabase.MIGRATION_2_3, ImportDatabase.MIGRATION_4_5) else arrayOf(ImportDatabase.MIGRATION_1_2,
                    ImportDatabase.MIGRATION_2_3, lastMigration, ImportDatabase.MIGRATION_4_5)
                room = Room.databaseBuilder(context, ImportDatabase::class.java, name)
                    .addMigrations(*migrations).allowMainThreadQueries().build()
                val failingRoom = room
                val error = assertThrows(IllegalStateException::class.java) { failingRoom.openHelper.writableDatabase }
                if (fault == Fault.THROW_AFTER_MIGRATION) assertTrue(error is InjectedMigrationFailure)
                if (fault == Fault.INVALID_RESULT) assertTrue(error.message.orEmpty().contains("Migration didn't properly handle"))
                if (fault == Fault.MISSING_PATH) assertTrue(error.message.orEmpty().contains("A migration from 2 to 5 was required but not found"))
                assertEquals(fault != Fault.MISSING_PATH, faultReached)
                room.close()
                room = null
                assertTrue("Failed migration must retain the database file", path.isFile)
                // Reopen with the legacy helper: downgrade would fail if user_version had advanced.
                legacyHelper.use { helper ->
                    val rolledBack = helper.writableDatabase
                    assertEquals(fromVersion, rolledBack.version)
                    assertEquals(beforeCatalog, catalog(rolledBack))
                    assertEquals(before, snapshot(tables) { rolledBack.query(it) })
                    rolledBack.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                        assertTrue(it.moveToFirst())
                        assertEquals(schema.getString("identityHash"), it.getString(0))
                    }
                }
                if (oldPhoto != null) {
                    assertArrayEquals(png, File(root, oldPhoto.relativePath).readBytes())
                    assertArrayEquals(png + byteArrayOf(2), File(root, secondOldPhoto!!.relativePath).readBytes())
                }
            }
            room = open()
            val migrated = room.openHelper.writableDatabase // Forces the real migration and Room validation.
            assertEquals(5, migrated.version)
            assertTrue(room.personalRoutes().list().isEmpty())
            assertNull(room.personalRoutes().snapshot("session-old"))
            assertEquals(before, snapshot(tables) { migrated.query(it) })
            assertEquals("旧活动标题", room.imports().activity("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").title)
            assertEquals("旧备注\n保留第二行", room.imports().activity("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").notes)
            val photos = ActivityPhotoRepository(room, photoFiles)
            if (oldPhoto != null) {
                val oldRows = photos.photosForActivity("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
                assertEquals(listOf(oldPhotoId, secondOldPhotoId), oldRows.map { it.id })
                oldRows.forEach { assertNull(it.caption); assertEquals(0L, it.sortOrder) }
                val oldRow = oldRows.first()
                assertArrayEquals(png, checkNotNull(photos.verifiedPhotoFile(oldPhotoId)).readBytes())
                assertTrue(photos.savePhotoCaption(oldRow.activityId, oldPhotoId, null, "升级后旧照片说明"))
            } else assertTrue(photos.photosForActivity("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").isEmpty())
            val photo = photos.attachPhoto("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "image/png") { (png + byteArrayOf(3)).inputStream() }
            assertTrue(photos.savePhotoCaption(photo.activityId, photo.id, null, "升级后新照片说明"))
            val originalOrder = photos.photosForActivity(photo.activityId).map { it.id }
            assertTrue(photos.reorderPhotos(photo.activityId, originalOrder, originalOrder.reversed()))
            val expectedPhotos = photos.photosForActivity(photo.activityId)
            room.close()
            room = open()
            val reopened = room.openHelper.writableDatabase
            assertEquals(5, reopened.version)
            assertEquals(before, snapshot(tables, photo.id) { reopened.query(it) })
            assertEquals(expectedPhotos, room.imports().activityPhotos("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"))
            val reopenedPhotos = ActivityPhotoRepository(room, photoFiles)
            assertArrayEquals(png + byteArrayOf(3), checkNotNull(reopenedPhotos.verifiedPhotoFile(photo.id)).readBytes())
            if (oldPhoto != null) {
                assertArrayEquals(png, checkNotNull(reopenedPhotos.verifiedPhotoFile(oldPhotoId)).readBytes())
                assertArrayEquals(png + byteArrayOf(2), checkNotNull(reopenedPhotos.verifiedPhotoFile(secondOldPhotoId)).readBytes())
            }
            reopened.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        } finally {
            room?.close()
            context.deleteDatabase(name)
        }
    }

    private fun catalog(db: SupportSQLiteDatabase): List<List<String?>> =
        db.query("SELECT type, name, tbl_name, sql FROM sqlite_master ORDER BY type, name").use { cursor ->
            buildList {
                while (cursor.moveToNext()) add((0 until cursor.columnCount).map { index ->
                    if (cursor.isNull(index)) null else cursor.getString(index)
                })
            }
        }

    private fun readFrozenSchema(fromVersion: Int): JSONObject {
        val relative = "schemas/com.example.shanji.dev.data.ImportDatabase/$fromVersion.json"
        val file = listOf(File(relative), File("app", relative), File("android-app/app", relative))
            .firstOrNull { it.isFile }
            ?: error("Frozen Room schema not found from ${File(".").absolutePath}")
        val schema = JSONObject(file.readText(Charsets.UTF_8))
        val identities = mapOf(1 to "aacf6e8b3868be614abfd9303e3e1437", 2 to "23f332a5c691f337032ff1b85c7a5a77",
            3 to "88ed56afc76efbf25742c8adaf55edeb", 4 to "69a98f4f30fe73058f478f66f96c16bb")
        assertEquals(identities.getValue(fromVersion), schema.getJSONObject("database").getString("identityHash"))
        return schema
    }

    private fun seedLegacy(db: SupportSQLiteDatabase, version: Int) {
        db.execSQL("""INSERT INTO track_assets VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            arrayOf<Any?>("asset-old", "synthetic-content", "tracks/imported/synthetic.gpx", "a".repeat(64),
                456L, "synthetic.gpx", 100L, 200L, "ready", "WGS84", "imported_original_gpx",
                "application/gpx+xml", "user_import"))
        db.execSQL("INSERT INTO track_summaries VALUES (?, ?, ?, ?)",
            arrayOf<Any?>("summary-old", "asset-old", "{\"synthetic\":true}", 300L))
        db.execSQL("INSERT INTO activities VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "asset-old", "summary-old", "2026-09-24", "source_time", "exact",
                "Asia/Shanghai", 101L, 199L, 100L, 400L, 7L, "旧活动标题", "旧备注\n保留第二行",
                null, "gpx_import", "completed"))
        db.execSQL("INSERT INTO activities VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("archived-old", "asset-old", "summary-old", "2026-09-23", "imported_on", "unknown",
                null, null, null, 50L, 800L, 5L, null, "归档备注", 800L, "gpx_import", "completed"))
        db.execSQL("INSERT INTO import_receipts VALUES (?, ?, ?, ?, ?)",
            arrayOf<Any?>("receipt-old", "synthetic-content", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", 500L, "committed"))
        db.execSQL("INSERT INTO pending_imports VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("pending-old", "pending-asset", "synthetic-pending", "b".repeat(64), 789L,
                null, "{\"pending\":true}", "2026-09-25", "imported_on", "unknown", null, null, null, 600L))
        if (version >= 2) db.execSQL("INSERT INTO active_sessions VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("session-old", "single", "recovery_required", "recordings/synthetic.journal",
                "recordings/synthetic.gpx", null, null, 100L, 650L, 640L, 4L, 3L, 2L,
                "1", "PROCESS_INTERRUPTED", null, 100L, 650L, 9L))
        if (version >= 2) db.execSQL("INSERT INTO active_sessions VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>("session-history", null, "completed", "recordings/history.journal",
                null, "asset-old", "tracks/imported/synthetic.gpx", 100L, 600L, null, 0L, 0L, 0L,
                "1", null, null, 100L, 600L, 2L))
    }

    /** Compare every old column, including nulls and all durable session/pending metadata. */
    private fun snapshot(tables: List<String>, excludedPhotoId: String? = null,
        query: (String) -> Cursor): Map<String, List<Map<String, String?>>> =
        tables.associateWith { table ->
            query("SELECT * FROM `$table` ORDER BY 1").use { cursor ->
                val rows = mutableListOf<Map<String, String?>>()
                while (cursor.moveToNext()) {
                    if (table == "activity_photos" && cursor.getString(cursor.getColumnIndexOrThrow("id")) == excludedPhotoId) continue
                    rows += cursor.columnNames.filter { table != "activity_photos" || it !in setOf("caption", "sortOrder") }.map { column ->
                        column to cursor.getColumnIndexOrThrow(column).let { position -> if (cursor.isNull(position)) null else cursor.getString(position) }
                    }.toMap()
                }
                rows
            }
        }
}
