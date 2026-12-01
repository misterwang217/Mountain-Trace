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

/** Disk-backed synthetic integration; no device location or private activity is read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ReferenceRecoveryContinuityTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private val context get() = RuntimeEnvironment.getApplication()
    private fun open() = Room.databaseBuilder(context, ImportDatabase::class.java,
        File(temp.root, "reference.db").absolutePath).allowMainThreadQueries().build()
    private fun sessions() = ActiveSessionRepository(db, root, syncDirectory = {})
    private fun fixture(name: String) = checkNotNull(javaClass.classLoader?.getResourceAsStream(name))
        .use { it.readBytes() }
    private fun sample(id: String, sequence: Long, segment: Int) = RecordedSample(
        id, sequence, segment, 30.0, 120.0 + sequence * .0001,
        1_790_000_000_000L + sequence * 5000, sequence * 5_000_000_000L,
        "gps", 5.0, 100.0, null, 1_790_000_000_050L + sequence * 5000)
    @Before fun setup() { root = temp.newFolder("private"); db = open() }
    @After fun cleanup() { db.close() }

    @Test fun interruptedReferenceSurvivesLibraryDeletionAndActivityReopen() {
        val original = fixture("normal_multitrack_multisegment.gpx")
        val routes = PersonalRouteRepository(db)
        val route = routes.importValidatedGpx(original, "Synthetic reference")
        val id = UUID.randomUUID().toString()
        var repository = sessions()
        var row = repository.start(id, route.id, route.revision)
        row = repository.beginRecording(id, row.revision)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            repository.appendCheckpoint(id, row.revision, sample(id, 1, 0), SampleQualityPolicy()).status)
        val snapshot = checkNotNull(routes.snapshot(id))
        val changed = routes.edit(route.id, route.revision, fixture("single_point.gpx"), "Changed")
        routes.delete(changed.id, changed.revision)
        val journal = File(root, "sessions/$id/track.journal")
        val confirmedBytes = journal.readBytes()

        // Close Room and reopen from disk, rather than retaining in-memory repository state.
        db.close()
        db = open()
        repository = sessions()
        val recovery = repository.recover(id)
        assertEquals(SessionRecoveryStatus.READY, recovery.status)
        assertEquals("recoverable", recovery.session.state)
        assertEquals(1L, recovery.session.durablePointCount)
        assertArrayEquals(confirmedBytes, journal.readBytes())
        // Export is deliberately available only after an activity has been completed.
        assertArrayEquals(original, checkNotNull(PersonalRouteRepository(db).snapshot(id)).gpxBytes)
        row = repository.resume(id, recovery.session.revision)
        assertEquals(1, row.currentSegmentNo)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            repository.appendCheckpoint(id, row.revision, sample(id, 2, 1), SampleQualityPolicy()).status)
        row = checkNotNull(db.sessions().session(id))
        RecordedSessionFinalizer(db, root, syncDirectory = {}).complete(id, row.revision)
        val assetPath = db.imports().asset(id).relativePath
        val saved = File(root, assetPath).readBytes()
        val summary = db.imports().summary(id).payloadJson

        db.close()
        db = open()
        val restored = checkNotNull(PersonalRouteRepository(db).snapshot(id))
        assertEquals(snapshot.routeId, restored.routeId)
        assertEquals(snapshot.localRevision, restored.localRevision)
        assertEquals(snapshot.sha256, restored.sha256)
        assertArrayEquals(original, PersonalRouteRepository(db).exportReferenceBytes(restored))
        assertEquals("completed", db.sessions().session(id)?.state)
        assertEquals(summary, db.imports().summary(id).payloadJson)
        assertArrayEquals(saved, File(root, db.imports().asset(id).relativePath).readBytes())
        val track = GpxImporter().parse(saved.inputStream(), CoordinateSystem.WGS84).track
        assertEquals(listOf(1, 1), track.segments.map { it.points.size })
        assertEquals(2, SummaryCodec.decode(summary).pointCount)
        println("REFERENCE_RECOVERY: disk reopen, library edit/delete, resume segments, final GPX and snapshot preserved")
    }
}
