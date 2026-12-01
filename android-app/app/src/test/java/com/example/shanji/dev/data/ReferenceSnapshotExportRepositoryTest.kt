package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.RecordedSample
import com.example.shanji.dev.domain.track.SampleQualityPolicy
import com.example.shanji.dev.domain.track.sha256
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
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
class ReferenceSnapshotExportRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val clock = Clock.fixed(Instant.parse("2026-10-25T04:00:00Z"), ZoneOffset.UTC)
    private val stores = mutableListOf<Store>()
    private val original = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><name>Departure original name</name><trkseg><trkpt lat="30" lon="118"><ele>100</ele></trkpt><trkpt lat="30.01" lon="118.01"><ele>110</ele></trkpt></trkseg></trk></gpx>""".toByteArray()

    private inner class Store(val name: String) {
        val root = temp.newFolder(name)
        private val databaseName = "$name.db"
        val db = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ImportDatabase::class.java,
            databaseName).addMigrations(ImportDatabase.MIGRATION_4_5).allowMainThreadQueries().build()
        val tracks = PrivateTrackFiles(root, syncDirectory = {})
        val routes = PersonalRouteRepository(db, clock)
        fun recorded(route: PersonalRouteRow): String {
            // Synthetic persistence checkpoint only; no Android location service is involved.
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
        fun replaceSnapshot(row: ActivityRouteSnapshotRow) = db.runInTransaction {
            db.personalRoutes().deleteSnapshot(row.sessionId)
            db.personalRoutes().insertSnapshot(row)
        }
        fun close() { db.close(); RuntimeEnvironment.getApplication().deleteDatabase(databaseName) }
    }
    private fun store(name: String) = Store(name).also { stores += it }
    @After fun close() { stores.forEach { it.close() } }
    private fun assertSnapshot(expected: ActivityRouteSnapshotRow, actual: ActivityRouteSnapshotRow) {
        assertEquals(expected.copy(gpxBytes = actual.gpxBytes), actual)
        assertArrayEquals(expected.gpxBytes, actual.gpxBytes)
    }

    @Test fun exportsDepartureBytesAfterCurrentRouteRenameReplacementAndDeletionWithoutChangingEvidence() {
        val s = store("rse1")
        val route = s.routes.importValidatedGpx(original, "Departure title")
        val activityId = s.recorded(route)
        val snapshot = checkNotNull(s.routes.snapshot(activityId))
        val activity = checkNotNull(s.db.imports().activityOrNull(activityId))
        val asset = checkNotNull(s.db.imports().assetOrNull(activity.assetId))
        val actualActivityBytes = checkNotNull(s.tracks.storedFile(asset)).readBytes()
        val renamed = s.routes.rename(route, "Current different title")
        val replacement = original.toString(Charsets.UTF_8).replace("30.01", "30.02").toByteArray()
        val current = s.routes.replace(renamed, replacement)
        assertArrayEquals(original, s.routes.exportReferenceBytes(snapshot))
        s.routes.delete(current)
        assertNull(s.routes.get(route.id))
        val first = s.routes.exportReferenceBytes(snapshot)
        assertArrayEquals(original, first)
        assertEquals(sha256(original), snapshot.sha256)
        assertTrue(first.toString(Charsets.UTF_8).contains("Departure original name"))
        first.fill(0)
        assertArrayEquals(original, s.routes.exportReferenceBytes(snapshot))
        assertEquals(activity, s.db.imports().activityOrNull(activityId))
        assertArrayEquals(actualActivityBytes, checkNotNull(s.tracks.storedFile(asset)).readBytes())
        assertSnapshot(snapshot, checkNotNull(s.routes.snapshot(activityId)))
    }

    @Test fun noneUnknownIncompleteAndCorruptStoredSnapshotsRejectWithoutMutatingTheStoredEvidence() {
        val s = store("rse2")
        val route = s.routes.importValidatedGpx(original, "Reference")
        val activityId = s.recorded(route)
        val snapshot = checkNotNull(s.routes.snapshot(activityId))
        val activity = checkNotNull(s.db.imports().activityOrNull(activityId))
        val invalidGpx = byteArrayOf(1)
        val oversized = ByteArray(PERSONAL_ROUTE_GPX_MAX_BYTES + 1) { 1 }
        val cases = listOf(
            ActivityRouteSnapshotRow(activityId, "none", clock.millis()),
            snapshot.copy(referenceState = "unknown"),
            snapshot.copy(routeId = null), snapshot.copy(title = " "), snapshot.copy(localRevision = 0),
            snapshot.copy(gpxBytes = null), snapshot.copy(sha256 = "bad"),
            snapshot.copy(gpxBytes = invalidGpx),
            snapshot.copy(gpxBytes = invalidGpx, sha256 = sha256(invalidGpx)),
            snapshot.copy(gpxBytes = oversized, sha256 = sha256(oversized)),
        )
        cases.forEach { invalid ->
            s.replaceSnapshot(invalid)
            assertThrows(Exception::class.java) { s.routes.exportReferenceBytes(invalid) }
            assertSnapshot(invalid, checkNotNull(s.routes.snapshot(activityId)))
            assertEquals(activity, s.db.imports().activityOrNull(activityId))
        }
        s.replaceSnapshot(snapshot)
        assertArrayEquals(original, s.routes.exportReferenceBytes(snapshot))
    }

    @Test fun obsoleteSnapshotAndMissingOrNoncompletedActivityRejectEvenWhenPayloadStillMatches() {
        val s = store("rse3")
        val route = s.routes.importValidatedGpx(original, "Reference")
        val activityId = s.recorded(route)
        val snapshot = checkNotNull(s.routes.snapshot(activityId))
        val activity = checkNotNull(s.db.imports().activityOrNull(activityId))
        val changed = snapshot.copy(title = "Changed snapshot metadata")
        s.replaceSnapshot(changed)
        assertThrows(IllegalStateException::class.java) { s.routes.exportReferenceBytes(snapshot) }
        assertArrayEquals(original, s.routes.exportReferenceBytes(changed))
        s.db.openHelper.writableDatabase.execSQL("UPDATE activities SET state='not_completed' WHERE id=?", arrayOf(activityId))
        assertThrows(IllegalStateException::class.java) { s.routes.exportReferenceBytes(changed) }
        s.db.openHelper.writableDatabase.execSQL("UPDATE activities SET state='completed' WHERE id=?", arrayOf(activityId))
        s.db.runInTransaction {
            s.db.imports().deleteActivityReceipts(activityId)
            assertEquals(1, s.db.imports().deleteCompletedActivity(activityId, activity.revision))
        }
        assertThrows(IllegalStateException::class.java) { s.routes.exportReferenceBytes(changed) }
        assertSnapshot(changed, checkNotNull(s.routes.snapshot(activityId)))
        assertArrayEquals(original, checkNotNull(s.routes.get(route.id)).gpxBytes)
    }
}
