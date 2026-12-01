package com.example.shanji.dev.ui

import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.RecordedSample
import com.example.shanji.dev.domain.track.SampleQualityPolicy
import com.example.shanji.dev.domain.track.sha256
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PersonalRouteLocalRoundTripTest {
    @get:Rule val temp = TemporaryFolder()
    private val clock = Clock.fixed(Instant.parse("2026-10-24T04:00:00Z"), ZoneOffset.UTC)
    private val direct = Executor { it.run() }
    private val stores = mutableListOf<Store>()
    private val original = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><name>Original GPX name</name><trkseg><trkpt lat="30" lon="118"><ele>100</ele></trkpt><trkpt lat="30.01" lon="118.01"><ele>110</ele></trkpt></trkseg></trk></gpx>""".toByteArray()

    private inner class Store(val name: String) {
        val root = temp.newFolder(name)
        val cache = File(root, "c").apply { mkdirs() }
        private val databaseName = "$name.db"
        var db = open()
        val tracks = PrivateTrackFiles(root, syncDirectory = {})
        val photos = ActivityPhotoFiles(root, syncDirectory = {})
        fun open() = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java,
            databaseName).addMigrations(ImportDatabase.MIGRATION_4_5).allowMainThreadQueries().build()
        fun reopen() { db.close(); db = open() }
        fun routes() = PersonalRouteRepository(db, clock)
        fun recorded(route: PersonalRouteRow): String {
            // Synthetic checkpoints exercise persistence; no Android location service is used.
            val sessions = ActiveSessionRepository(db, root, clock, syncDirectory = {})
            val started = sessions.start(UUID.randomUUID().toString(), route.id, route.revision)
            val recording = sessions.beginRecording(started.id, started.revision)
            val sample = RecordedSample(started.id, 1, 0, 30.0, 118.0, clock.millis(),
                1_000_000_000, "gps", 5.0, 100.0, null, clock.millis() + 50)
            sessions.appendCheckpoint(started.id, recording.revision, sample, SampleQualityPolicy())
            val row = checkNotNull(db.sessions().session(started.id))
            RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {}).complete(row.id, row.revision)
            return started.id
        }
        fun close() { db.close(); RuntimeEnvironment.getApplication().deleteDatabase(databaseName) }
    }

    private fun store(name: String) = Store(name).also { stores += it }
    @After fun close() { stores.forEach { it.close() } }

    @Test fun previewImportRenameReplaceExportArchiveRestoreAndDeleteKeepHistoricalEvidenceIndependent() {
        val source = store("lr1")
        var importState = PersonalRouteImportState()
        var imported: PersonalRouteRow? = null
        val importer = PersonalRouteImportController({ bytes, title -> source.routes().importValidatedGpx(bytes, title) },
            direct, { it() }, { importState = it }, { imported = it })
        importer.begin {}
        importer.destination { "original.gpx" to original }
        assertNotNull(importState.preview)
        assertEquals(sha256(original), importState.preview!!.sha256)
        assertTrue(source.routes().list().isEmpty())
        assertTrue(source.db.imports().activities().isEmpty())
        importer.editName("  Planned local route  ")
        importer.confirm()
        val first = checkNotNull(imported)
        assertEquals("Planned local route", first.title)
        assertArrayEquals(original, first.gpxBytes)
        assertNull(routeSourceContentLabel(first.sourceRouteId, first.sourceVersionId, first.sourceSha256, first.sha256))
        assertTrue(source.db.imports().activities().isEmpty())

        val activityId = source.recorded(first)
        val historic = checkNotNull(source.routes().snapshot(activityId))
        val renamed = source.routes().rename(first, "Renamed current route")
        assertEquals(first.revision, renamed.revision)
        assertArrayEquals(original, renamed.gpxBytes)
        assertEquals("Planned local route", historic.title)
        val replacementBytes = original.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
        var replaceState = PersonalRouteReplaceState()
        var replaced: PersonalRouteRow? = null
        val replacer = PersonalRouteReplaceController(source.routes()::exportBytes, source.routes()::replace,
            direct, { it() }, { replaceState = it }, { replaced = it })
        replacer.begin(renamed) {}
        replacer.destination { replacementBytes }
        assertNotNull(replaceState.proposal)
        assertArrayEquals(original, source.routes().get(first.id)!!.gpxBytes)
        replacer.confirm()
        val current = checkNotNull(replaced)
        assertEquals(2L, current.revision)
        assertEquals(renamed.title, current.title)
        assertEquals(first.createdAtMs, current.createdAtMs)
        assertTrue(current.updatedAtMs > renamed.updatedAtMs)
        assertNull(current.sourceRouteId)
        assertNull(current.sourceVersionId)
        assertNull(current.sourceSha256)
        assertNull(current.downloadedAtMs)
        assertArrayEquals(original, source.routes().snapshot(activityId)!!.gpxBytes)
        assertEquals(1L, source.routes().snapshot(activityId)!!.localRevision)

        val exported = File(source.cache, "current.gpx")
        var exportState = PersonalRouteExportState()
        var exportName: String? = null
        val exporter = PersonalRouteExportController(source.routes()::exportBytes, direct, { it() }, { exportState = it })
        exporter.prepare(current) { exportName = it }
        assertEquals(originalGpxDisplayName(current.title, null, ""), exportName)
        exporter.destination { bytes ->
            saveVerifiedOriginalGpx({ bytes.inputStream() }, { exported.outputStream() }, bytes.size.toLong(), current.sha256)
        }
        assertTrue(exportState.message!!.contains("已导出"))
        assertArrayEquals(replacementBytes, exported.readBytes())
        assertTrue(exported.readText().contains("Original GPX name"))

        val artifact = PersonalArchiveRepository(source.db, source.tracks, source.photos, source.cache, clock).createPersonalArchive()
        val target = store("lr2")
        val other = target.routes().importValidatedGpx(original, "Unrelated target route")
        val restorer = PersonalArchiveRestoreRepository(target.db, target.tracks, target.photos, target.cache, clock)
        val preview = restorer.prepareRestore { artifact.file.inputStream() }
        assertEquals(1, preview.routesToAdd)
        assertEquals(1, preview.referenceSnapshotsToAdd)
        val restored = restorer.commitRestore(preview)
        assertEquals(1, restored.routesAdded)
        assertEquals(1, restored.referenceSnapshotsAdded)
        target.reopen()
        val actual = checkNotNull(target.routes().get(current.id))
        assertEquals(current.copy(gpxBytes = actual.gpxBytes), actual)
        assertArrayEquals(replacementBytes, actual.gpxBytes)
        val restoredSnapshot = checkNotNull(target.routes().snapshot(activityId))
        assertEquals(historic.copy(gpxBytes = restoredSnapshot.gpxBytes), restoredSnapshot)
        assertArrayEquals(original, restoredSnapshot.gpxBytes)
        assertEquals("Planned local route", restoredSnapshot.title)
        assertEquals(1L, restoredSnapshot.localRevision)
        assertNotNull(target.db.imports().activityOrNull(activityId))
        assertEquals(1, target.db.imports().activities().size)

        target.routes().delete(PersonalRouteDeletion(actual).expected)
        target.reopen()
        assertNull(target.routes().get(actual.id))
        assertEquals(listOf(other.id), target.routes().list().map { it.id })
        assertArrayEquals(original, target.routes().get(other.id)!!.gpxBytes)
        assertArrayEquals(original, target.routes().snapshot(activityId)!!.gpxBytes)
        assertEquals(1L, target.routes().snapshot(activityId)!!.localRevision)
        assertEquals(1, target.db.imports().activities().size)
        assertArrayEquals(replacementBytes, exported.readBytes())
    }
}
