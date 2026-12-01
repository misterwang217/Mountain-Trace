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
class ReferenceSnapshotExportRoundTripTest {
    @get:Rule val temp = TemporaryFolder()
    private val clock = Clock.fixed(Instant.parse("2026-10-25T04:00:00Z"), ZoneOffset.UTC)
    private val direct = Executor { it.run() }
    private val stores = mutableListOf<Store>()
    private val original = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><name>Original GPX name</name><trkseg><trkpt lat="30" lon="118"><ele>100</ele><time>2020-01-01T00:00:00Z</time></trkpt><trkpt lat="30.01" lon="118.01"><ele>110</ele><time>2020-01-01T00:00:01Z</time></trkpt></trkseg></trk></gpx>""".toByteArray()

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

    @Test fun deletedCurrentRouteReferenceExportsAndReimportsWithoutChangingHistoricalEvidence() {
        val store = store("ref-rt")
        val departure = store.routes().importValidatedGpx(original, "Departure reference",
            CommunityRouteSource("community-route", "source-v1", sha256(original), clock.millis()))
        val activityId = store.recorded(departure)
        val snapshot = checkNotNull(store.routes().snapshot(activityId))
        val activity = checkNotNull(store.db.imports().activityOrNull(activityId))
        val asset = checkNotNull(store.db.imports().assetOrNull(activity.assetId))
        val actualTrack = checkNotNull(store.tracks.storedFile(asset))
        val actualBytes = actualTrack.readBytes()
        assertFalse(original.contentEquals(actualBytes))
        val renamed = store.routes().rename(departure, "Current renamed")
        val changedBytes = original.toString(Charsets.UTF_8).replace("30.01", "30.02")
            .replace("Original GPX name", "Current file name").toByteArray()
        val changed = store.routes().replace(renamed, changedBytes)
        store.routes().delete(changed)
        assertTrue(store.routes().list().isEmpty())

        var exportState = PersonalRouteExportState()
        var filename: String? = null
        val exporter = VerifiedGpxExportController<ActivityRouteSnapshotRow>(store.routes()::exportReferenceBytes,
            direct, { it() }, { exportState = it },
            { "reference-" + originalGpxDisplayName(it.title, null, "") })
        val frozen = snapshot.copy(gpxBytes = snapshot.gpxBytes!!.copyOf())
        exporter.prepare(frozen) { filename = it }
        assertEquals("reference-shanji-Departure reference.gpx", filename)
        val output = File(store.cache, "reference.gpx")
        exporter.destination { bytes ->
            saveVerifiedOriginalGpx({ bytes.inputStream() }, { output.outputStream() },
                bytes.size.toLong(), checkNotNull(snapshot.sha256))
        }
        assertTrue(exportState.message.orEmpty().contains("已导出"))
        assertArrayEquals(original, output.readBytes())
        assertFalse(changedBytes.contentEquals(output.readBytes()))
        assertFalse(actualBytes.contentEquals(output.readBytes()))
        assertTrue(output.readText().contains("Original GPX name"))
        assertTrue(output.readText().contains("2020-01-01T00:00:00Z"))

        var importState = PersonalRouteImportState()
        var imported: PersonalRouteRow? = null
        val importer = PersonalRouteImportController({ bytes, title -> store.routes().importValidatedGpx(bytes, title) },
            direct, { it() }, { importState = it }, { imported = it })
        importer.begin {}
        importer.destination { output.name to output.readBytes() }
        assertNotNull(importState.preview)
        assertTrue(store.routes().list().isEmpty())
        importer.editName("Reused historical reference")
        importer.confirm()
        val copy = checkNotNull(imported)
        assertNotEquals(departure.id, copy.id)
        assertEquals(1L, copy.revision)
        assertEquals("Reused historical reference", copy.title)
        assertArrayEquals(original, copy.gpxBytes)
        assertNull(copy.sourceRouteId)
        assertNull(copy.sourceVersionId)
        assertNull(copy.sourceSha256)
        assertNull(copy.downloadedAtMs)
        store.reopen()
        val reopened = checkNotNull(store.routes().get(copy.id))
        assertEquals(copy.copy(gpxBytes = reopened.gpxBytes), reopened)
        assertArrayEquals(original, reopened.gpxBytes)
        val historic = checkNotNull(store.routes().snapshot(activityId))
        assertEquals(snapshot.copy(gpxBytes = historic.gpxBytes), historic)
        assertArrayEquals(original, historic.gpxBytes)
        assertEquals(departure.id, historic.routeId)
        assertEquals("community-route", historic.sourceRouteId)
        assertEquals("source-v1", historic.sourceVersionId)
        assertEquals(listOf(activity), store.db.imports().activities())
        assertArrayEquals(actualBytes, checkNotNull(store.tracks.storedFile(asset)).readBytes())
        store.routes().delete(reopened)
        store.reopen()
        assertTrue(store.routes().list().isEmpty())
        assertArrayEquals(original, store.routes().snapshot(activityId)!!.gpxBytes)
        assertEquals(listOf(activity), store.db.imports().activities())
        assertArrayEquals(actualBytes, checkNotNull(store.tracks.storedFile(asset)).readBytes())
        assertArrayEquals(original, output.readBytes())
    }
}
