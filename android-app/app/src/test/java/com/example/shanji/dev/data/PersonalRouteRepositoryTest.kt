package com.example.shanji.dev.data

import com.example.shanji.dev.ui.PersonalRouteImportController
import com.example.shanji.dev.ui.PersonalRouteImportState
import java.util.concurrent.Executor
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.example.shanji.dev.domain.track.sha256
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PersonalRouteRepositoryTest {
    private val name = "routes-${UUID.randomUUID()}.db"
    private lateinit var db: ImportDatabase
    private val context get() = RuntimeEnvironment.getApplication()
    private val gpx = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="30.01" lon="118"/></trkseg></trk></gpx>""".toByteArray()
    private fun open() = Room.databaseBuilder(context, ImportDatabase::class.java, name)
        .addMigrations(ImportDatabase.MIGRATION_4_5).allowMainThreadQueries().build()
    private fun repo() = PersonalRouteRepository(db)
    private fun source() = CommunityRouteSource("remote", "v1", sha256(gpx), 123)
    @Before fun setup() { db = open() }
    @After fun teardown() { db.close(); context.deleteDatabase(name) }

    @Test fun previewConfirmationImportsIndependentLocalCopiesWithoutActivityWrites() {
        var state = PersonalRouteImportState()
        val controller = PersonalRouteImportController({ bytes, name -> repo().importValidatedGpx(bytes, name) },
            Executor { it.run() }, { it() }, { state = it }, {})
        repeat(2) {
            controller.begin {}; controller.destination { "Plan.gpx" to gpx }
            assertEquals(it, repo().list().size)
            assertEquals(sha256(gpx), state.preview!!.sha256)
            controller.confirm()
        }
        val routes = repo().list()
        assertEquals(2, routes.size)
        assertNotEquals(routes[0].id, routes[1].id)
        for (route in routes) {
            assertArrayEquals(gpx, route.gpxBytes)
            assertEquals(1L, route.revision)
            assertNull(route.sourceRouteId); assertNull(route.sourceVersionId); assertNull(route.sourceSha256)
        }
        assertEquals(0, db.imports().activities().size)
        db.close(); db = open()
        assertEquals(2, repo().list().size)
    }

    @Test fun confirmedDeletionRejectsRenameSameRevisionAndChangedBytesAndKeepsSnapshots() {
        val route = repo().importValidatedGpx(gpx, "Plan", source())
        db.runInTransaction { repo().captureInTransaction("delete-snapshot", route.id, route.revision) }
        val renamed = repo().rename(route, "New name")
        assertEquals(route.revision, renamed.revision)
        try { repo().delete(route); fail("old confirmation deleted renamed row") } catch (_: IllegalStateException) {}
        assertEquals("New name", repo().get(route.id)!!.title)
        val altered = renamed.copy(gpxBytes = renamed.gpxBytes.copyOf().also { it[0] = 0 })
        try { repo().delete(altered); fail("different bytes accepted") } catch (_: IllegalStateException) {}
        val changed = repo().replace(renamed, gpx.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray())
        try { repo().delete(renamed); fail("old revision accepted") } catch (_: IllegalStateException) {}
        assertArrayEquals(changed.gpxBytes, repo().get(route.id)!!.gpxBytes)
        assertEquals(0, db.imports().activities().size)
        repo().delete(changed)
        assertNull(repo().get(route.id))
        assertArrayEquals(gpx, repo().snapshot("delete-snapshot")!!.gpxBytes)
        try { repo().delete(changed); fail("missing row accepted") } catch (_: IllegalStateException) {}
        assertTrue(repo().list().isEmpty())
        assertEquals(0, db.imports().activities().size)
        db.close(); db = open()
        assertTrue(repo().list().isEmpty())
        assertArrayEquals(gpx, repo().snapshot("delete-snapshot")!!.gpxBytes)
    }

    @Test fun exportReturnsExactIndependentBytesAndRejectsStaleOrCorruptSource() {
        val route = repo().importValidatedGpx(gpx, "Original", source())
        val renamed = repo().rename(route, "Display only")
        try { repo().exportBytes(route); fail("stale title") } catch (_: IllegalStateException) { }
        val bytes = repo().exportBytes(renamed)
        assertArrayEquals(gpx, bytes)
        bytes[0] = 0
        assertArrayEquals(gpx, repo().get(route.id)!!.gpxBytes)
        assertEquals(renamed.updatedAtMs, repo().get(route.id)!!.updatedAtMs)
        val corrupt = renamed.copy(gpxBytes = "broken".toByteArray())
        try { repo().exportBytes(corrupt); fail("mismatched bytes") } catch (_: IllegalStateException) { }
        repo().delete(route.id, route.revision)
        try { repo().exportBytes(renamed); fail("deleted source") } catch (_: IllegalStateException) { }
    }

    @Test fun replacementPreservesSourceAndSnapshotAndRejectsObsoleteTarget() {
        val route = repo().importValidatedGpx(gpx, "Keep title", source())
        db.runInTransaction { repo().captureInTransaction("replace-snapshot", route.id, route.revision) }
        assertEquals(route.updatedAtMs, repo().replace(route, gpx).updatedAtMs)
        assertEquals(1L, repo().get(route.id)!!.revision)
        val bytes = gpx.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
        val replaced = repo().replace(route, bytes)
        assertEquals(2L, replaced.revision)
        assertTrue(replaced.updatedAtMs > route.updatedAtMs)
        assertEquals(route.title, replaced.title)
        assertEquals(route.createdAtMs, replaced.createdAtMs)
        assertEquals(route.sourceRouteId, replaced.sourceRouteId)
        assertEquals(route.sourceVersionId, replaced.sourceVersionId)
        assertEquals(route.sourceSha256, replaced.sourceSha256)
        assertEquals(route.downloadedAtMs, replaced.downloadedAtMs)
        assertArrayEquals(bytes, replaced.gpxBytes)
        assertArrayEquals(gpx, repo().snapshot("replace-snapshot")!!.gpxBytes)
        assertEquals(1L, repo().snapshot("replace-snapshot")!!.localRevision)
        try { repo().replace(route, gpx); fail("stale revision") } catch (_: IllegalStateException) {}
        val renamed = repo().rename(replaced, "Changed")
        try { repo().replace(replaced, gpx); fail("stale name") } catch (_: IllegalStateException) {}
        try { repo().replace(renamed, byteArrayOf(1)); fail("invalid GPX") } catch (_: Exception) {}
        assertArrayEquals(bytes, repo().get(route.id)!!.gpxBytes)
        db.close(); db = open()
        assertArrayEquals(bytes, repo().get(route.id)!!.gpxBytes)
        repo().delete(route.id, 2)
        try { repo().replace(renamed, gpx); fail("deleted recreated") } catch (_: IllegalStateException) {}
        assertTrue(repo().list().isEmpty())
        assertArrayEquals(gpx, repo().snapshot("replace-snapshot")!!.gpxBytes)
    }

    @Test fun renamePreservesContentSourceAndHistoricalSnapshot() {
        val route = repo().importValidatedGpx(gpx, "Plan", source())
        db.runInTransaction { repo().captureInTransaction("rename-snapshot", route.id, route.revision) }
        val renamed = repo().rename(route, "  New title  ")
        assertEquals("New title", renamed.title)
        assertEquals(route.revision, renamed.revision)
        assertEquals(route.sha256, renamed.sha256)
        assertArrayEquals(route.gpxBytes, renamed.gpxBytes)
        assertEquals(route.sourceVersionId, renamed.sourceVersionId)
        assertEquals(route.sourceSha256, renamed.sourceSha256)
        assertEquals("Plan", repo().snapshot("rename-snapshot")!!.title)
        try { repo().rename(route, "Conflict"); fail("stale title accepted") } catch (_: IllegalStateException) { }
        assertEquals(renamed.updatedAtMs, repo().rename(renamed, "New title").updatedAtMs)
        for (title in listOf(" ", "x".repeat(121))) {
            try { repo().rename(renamed, title); fail("invalid title") } catch (_: IllegalArgumentException) { }
        }
        db.close(); db = open()
        assertEquals("New title", repo().get(route.id)!!.title)
        repo().delete(route.id, route.revision)
        try { repo().rename(renamed, "Deleted"); fail("deleted recreated") } catch (_: IllegalStateException) { }
        assertTrue(repo().list().isEmpty())
        assertEquals("Plan", repo().snapshot("rename-snapshot")!!.title)
    }

    @Test fun importIsSeparateAndRemoteRedownloadPreservesLocalEdit() {
        val route = repo().importValidatedGpx(gpx, "Plan", source())
        assertEquals(0, db.imports().activities().size)
        assertEquals(route.id, repo().importValidatedGpx(gpx, "Other title", source()).id)
        val edited = gpx.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
        repo().edit(route.id, 1, edited, "Edited")
        val duplicate = repo().importValidatedGpx(gpx, "Plan", source())
        assertEquals(2L, duplicate.revision)
        assertArrayEquals(edited, duplicate.gpxBytes)
        assertEquals(sha256(gpx), duplicate.sourceSha256)
        assertEquals(1, repo().list().size)
        try {
            repo().importValidatedGpx(edited, "Changed remote", source().copy(sha256 = sha256(edited)))
            fail("changed remote version accepted")
        } catch (_: IllegalStateException) { }
    }

    @Test fun pythonPublishedCopyImportsWithExactVersionHash() {
        val loader = checkNotNull(javaClass.classLoader)
        val content = checkNotNull(loader.getResourceAsStream("community/synthetic-community-published.gpx")).use { it.readBytes() }
        val metadata = JSONObject(checkNotNull(loader.getResourceAsStream("community/synthetic-community-published.json"))
            .use { it.readBytes().toString(Charsets.UTF_8) })
        assertEquals(metadata.getString("sha256"), sha256(content))
        val route = repo().importValidatedGpx(content, "Published synthetic route",
            CommunityRouteSource("synthetic-community", "policy-v2-version", metadata.getString("sha256"), 123))
        assertArrayEquals(content, route.gpxBytes)
        assertEquals(0, db.imports().activities().size)
        db.runInTransaction { repo().captureInTransaction("published-start", route.id, route.revision) }
        assertEquals(route.sha256, repo().snapshot("published-start")?.sha256)
    }

    @Test fun snapshotSurvivesEditDeleteAndReopen() {
        val route = repo().importValidatedGpx(gpx, "Plan", source())
        db.runInTransaction { repo().captureInTransaction("session", route.id, 1) }
        repo().edit(route.id, 1, gpx + byteArrayOf(32), "Edited")
        repo().delete(route.id, 2)
        db.close(); db = open()
        val snapshot = checkNotNull(repo().snapshot("session"))
        assertEquals("referenced", snapshot.referenceState)
        assertEquals(1L, snapshot.localRevision)
        assertArrayEquals(gpx, snapshot.gpxBytes)
        assertEquals(source().sha256, snapshot.sourceSha256)
        assertTrue(repo().list().isEmpty())
    }

    @Test fun noneAndUnknownAreDistinctAndInvalidReferenceRollsBack() {
        assertNull(repo().snapshot("old-session"))
        db.runInTransaction { repo().captureInTransaction("independent", null, null) }
        assertEquals("none", repo().snapshot("independent")!!.referenceState)
        val route = repo().importValidatedGpx(gpx, "Plan")
        for ((id, revision) in listOf(route.id to 2L, "missing" to 1L)) {
            try {
                db.runInTransaction { repo().captureInTransaction("failed", id, revision) }
                fail("invalid reference accepted")
            } catch (_: IllegalStateException) { }
            assertNull(repo().snapshot("failed"))
        }
        try { repo().captureInTransaction("outside", route.id, 1); fail("no transaction") }
        catch (_: IllegalStateException) { }
    }

    @Test fun invalidOrHashMismatchedInputNeverCreatesRoute() {
        try { repo().importValidatedGpx(ByteArray(PERSONAL_ROUTE_GPX_MAX_BYTES + 1), "Too large"); fail("limit") }
        catch (_: IllegalArgumentException) { }
        try { repo().importValidatedGpx(gpx, "Plan", source().copy(sha256 = "0".repeat(64))); fail("hash") }
        catch (_: IllegalArgumentException) { }
        try { repo().importValidatedGpx("<!DOCTYPE gpx><gpx/>".toByteArray(), "Bad"); fail("XML") }
        catch (_: Exception) { }
        assertTrue(repo().list().isEmpty())
    }

    @Test fun frozenV4MigrationPreservesActivityAndPhoto() {
        db.close(); context.deleteDatabase(name)
        val path = "schemas/com.example.shanji.dev.data.ImportDatabase/4.json"
        val file = listOf(File(path), File("app", path)).first { it.isFile }
        val schema = JSONObject(file.readText()).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(sql: SupportSQLiteDatabase) {
                        val entities = schema.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            sql.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) sql.execSQL(indices.getJSONObject(j)
                                .getString("createSql").replace("\${TABLE_NAME}", table))
                            if (table in setOf("track_assets", "track_summaries", "activities", "activity_photos")) {
                                val fields = entity.getJSONArray("fields")
                                val columns = mutableListOf<String>()
                                val values = mutableListOf<Any?>()
                                for (j in 0 until fields.length()) {
                                    val field = fields.getJSONObject(j)
                                    val column = field.getString("columnName")
                                    columns += "`$column`"
                                    values += when {
                                        column in setOf("id", "assetId", "summaryId", "activityId") -> "retained"
                                        !field.optBoolean("notNull", false) -> null
                                        field.getString("affinity") == "INTEGER" -> 1L
                                        else -> "retained-$column"
                                    }
                                }
                                sql.execSQL("INSERT INTO `$table` (${columns.joinToString()}) VALUES (${columns.joinToString { "?" }})", values.toTypedArray())
                            }
                        }
                        val queries = schema.getJSONArray("setupQueries")
                        for (i in 0 until queries.length()) sql.execSQL(queries.getString(i))
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("fixture")
                }).build())
        helper.writableDatabase; helper.close()
        db = open()
        assertEquals(5, db.openHelper.writableDatabase.version)
        assertEquals("retained", db.imports().activity("retained").assetId)
        assertEquals("retained-relativePath", db.imports().activityPhoto("retained")!!.relativePath)
        assertTrue(repo().list().isEmpty())
        assertNull(repo().snapshot("retained"))
    }
}
