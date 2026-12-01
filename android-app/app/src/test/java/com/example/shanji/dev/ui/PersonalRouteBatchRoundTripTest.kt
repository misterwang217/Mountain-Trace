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
class PersonalRouteBatchRoundTripTest {
    @get:Rule val temp = TemporaryFolder()
    private val clock = Clock.fixed(Instant.parse("2026-10-25T04:00:00Z"), ZoneOffset.UTC)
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

    private class Queue : Executor {
        val jobs = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { jobs += command }
        fun run() = jobs.removeAt(0).run()
    }

    @Test fun batchConfirmationSelectedArchiveAndRepeatedRestoreKeepExistingActivitiesAndSnapshots() {
        val source = store("brt-src")
        val existing = source.routes().importValidatedGpx(original, "Existing route")
        val activityId = source.recorded(existing)
        val activityBefore = checkNotNull(source.db.imports().activityOrNull(activityId))
        val snapshotBefore = checkNotNull(source.routes().snapshot(activityId))
        val assetBefore = checkNotNull(source.db.imports().assetOrNull(activityBefore.assetId))
        val activityBytes = checkNotNull(source.tracks.storedFile(assetBefore)).readBytes()
        val secondBytes = original.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
        val queue = Queue()
        val posts = mutableListOf<() -> Unit>()
        var state = PersonalRouteBatchImportState()
        val added = mutableListOf<PersonalRouteRow>()
        val importer = PersonalRouteBatchImportController({ bytes, title -> source.routes().importValidatedGpx(bytes, title) },
            queue, { posts += it }, { state = it }, { added += it })
        fun complete() { queue.run(); posts.removeAt(0)() }
        importer.begin {}
        importer.destination(listOf({ "A.gpx" to original.copyOf() }, { "broken.gpx" to byteArrayOf(1) },
            { "B.gpx" to secondBytes.copyOf() }))
        complete()
        assertEquals(1, source.routes().list().size)
        importer.editName("Batch A"); importer.confirm(); complete()
        assertTrue(state.awaitingNext)
        assertEquals(1, added.size)
        assertTrue(queue.jobs.isEmpty())
        importer.next(); complete()
        assertNull(state.current.preview)
        importer.skip()
        assertEquals(1, state.skippedCount)
        importer.next(); complete()
        assertEquals(2, source.routes().list().size)
        importer.editName("Batch B"); importer.confirm(); complete()
        assertTrue(state.finished)
        assertEquals(2, state.savedCount)
        assertEquals(1, state.skippedCount)
        assertArrayEquals(original, added[0].gpxBytes)
        assertArrayEquals(secondBytes, added[1].gpxBytes)
        assertTrue(added.all { it.sourceRouteId == null && it.sourceVersionId == null && it.sourceSha256 == null })
        // A new unfinished batch is cancelled without creating another route.
        importer.begin {}; importer.destination(listOf({ "cancel.gpx" to original.copyOf() })); complete()
        importer.close(); importer.confirm()
        assertEquals(3, source.routes().list().size)
        assertEquals(listOf(activityBefore), source.db.imports().activities())
        assertArrayEquals(activityBytes, checkNotNull(source.tracks.storedFile(assetBefore)).readBytes())
        assertArrayEquals(snapshotBefore.gpxBytes, source.routes().snapshot(activityId)!!.gpxBytes)

        var selection = PersonalRouteUiState(routes = source.routes().list(), selected = existing, searchQuery = "Batch A")
            .withVisibleRoutesSelectedForBackup()
        selection = selection.copy(searchQuery = "Batch B").withVisibleRoutesSelectedForBackup()
        selection = selection.copy(searchQuery = "Batch A")
        assertEquals(1, selection.visibleRoutes.size)
        assertEquals(added.map { it.id }.toSet(), selection.backupSelectedIds)
        assertEquals(existing.id, selection.selected!!.id)
        val request = PersonalRouteBackupRequest(selection.routes.filter { it.id in selection.backupSelectedIds })
        assertEquals(2, request.count)
        assertTrue(request.isCurrent(source.routes().list()))
        val archives = PersonalArchiveRepository(source.db, source.tracks, source.photos, source.cache, clock)
        val artifact = archives.createSelectedRouteArchive(request.routes)
        val archiveBytes = artifact.file.readBytes()
        java.util.zip.ZipFile(artifact.file).use { zip ->
            assertEquals(setOf("manifest.json") + added.map { "routes/${it.id}/track.gpx" },
                zip.entries().asSequence().map { it.name }.toSet())
        }

        val target = store("brt-dst")
        val targetExisting = target.routes().importValidatedGpx(original, "Target existing")
        val targetActivity = target.recorded(targetExisting)
        val targetActivityBefore = checkNotNull(target.db.imports().activityOrNull(targetActivity))
        val targetAsset = checkNotNull(target.db.imports().assetOrNull(targetActivityBefore.assetId))
        val targetActivityBytes = checkNotNull(target.tracks.storedFile(targetAsset)).readBytes()
        val targetSnapshot = checkNotNull(target.routes().snapshot(targetActivity))
        val restorer = PersonalArchiveRestoreRepository(target.db, target.tracks, target.photos, target.cache, clock)
        val preview = restorer.prepareRestore { archiveBytes.inputStream() }
        assertEquals(0, preview.activityCount)
        assertEquals(0, preview.referenceSnapshotsToAdd)
        assertEquals(2, preview.routesToAdd)
        assertTrue(preview.routeDecisions.all { it.outcome == ArchiveRouteRestoreOutcome.ADD })
        assertEquals(2, restorer.commitRestore(preview).routesAdded)
        target.reopen()
        for (expected in added) {
            val actual = checkNotNull(target.routes().get(expected.id))
            assertEquals(expected.copy(gpxBytes = actual.gpxBytes), actual)
            assertArrayEquals(expected.gpxBytes, actual.gpxBytes)
        }
        assertNull(target.routes().get(existing.id))
        val repeated = PersonalArchiveRestoreRepository(target.db, target.tracks, target.photos, target.cache, clock)
        val repeatPreview = repeated.prepareRestore { archiveBytes.inputStream() }
        assertEquals(0, repeatPreview.routesToAdd)
        assertEquals(2, repeatPreview.existingRoutes)
        assertTrue(repeatPreview.routeDecisions.all { it.outcome == ArchiveRouteRestoreOutcome.EXISTING })
        assertEquals(2, repeated.commitRestore(repeatPreview).existingRoutesSkipped)
        target.routes().delete(checkNotNull(target.routes().get(added[1].id)))
        target.reopen()
        assertEquals(setOf(targetExisting.id, added[0].id), target.routes().list().map { it.id }.toSet())
        assertArrayEquals(original, target.routes().get(added[0].id)!!.gpxBytes)
        assertEquals(listOf(targetActivityBefore), target.db.imports().activities())
        assertArrayEquals(targetActivityBytes, checkNotNull(target.tracks.storedFile(targetAsset)).readBytes())
        val snapshotAfter = checkNotNull(target.routes().snapshot(targetActivity))
        assertEquals(targetSnapshot.copy(gpxBytes = snapshotAfter.gpxBytes), snapshotAfter)
        assertArrayEquals(targetSnapshot.gpxBytes, snapshotAfter.gpxBytes)
        assertArrayEquals(archiveBytes, artifact.file.readBytes())
        assertTrue(archives.deleteTemporaryArchive(artifact))
    }
}
