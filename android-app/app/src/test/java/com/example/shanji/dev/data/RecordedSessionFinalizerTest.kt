package com.example.shanji.dev.data

import androidx.room.Room
import com.example.shanji.dev.domain.track.*
import java.io.File
import java.io.RandomAccessFile
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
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
class RecordedSessionFinalizerTest {    @Test fun pressurePersistsInGpxAndSummaryWhileGpsHeightRemainsOriginal() {        val repository = sessions()        var row = repository.start(UUID.randomUUID().toString())        row = repository.beginRecording(row.id, row.revision)        for (i in 1L..3L) {            val point = sample(row.id, i).copy(elapsedRealtimeNanos = i * 5_000_000_000L,                capturedAtMsUtc = 1_790_000_000_000L + i * 5000,                receivedAtMsUtc = 1_790_000_000_050L + i * 5000,                altitudeM = 100.0 + i * 10,                pressure = PressureObservation(1013.25, i * 5_000_000_000L - 100_000_000))            assertEquals(SampleDecisionStatus.ACCEPTED,                repository.appendCheckpoint(row.id, row.revision, point, SampleQualityPolicy()).status)            row = db.sessions().session(row.id)!!        }        RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {}).complete(row.id, row.revision)        val payload = db.imports().summary(row.id).payloadJson        val summary = SummaryCodec.decode(payload)        assertEquals(RECORDED_PRESSURE_ANALYZER_VERSION, summary.analyzerVersion)        assertTrue(summary.qualityFlags.contains(BAROMETRIC_ELEVATION_FLAG))        assertEquals(0.0, summary.metrics.getValue("elevation_gain").value!!, 0.0)        val bytes = File(root, db.imports().asset(row.id).relativePath).readBytes()        assertTrue(bytes.toString(Charsets.UTF_8).contains("<sj:pressure_elapsed_ns>"))        val track = GpxImporter().parse(bytes.inputStream(), CoordinateSystem.WGS84).track        assertEquals(listOf(110.0, 120.0, 130.0), track.segments.single().points.map { it.elevationM })        assertTrue(RouteElevationAnalysis.build(track).usesBarometricElevation)        RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {}).complete(row.id, row.revision)        assertEquals(payload, db.imports().summary(row.id).payloadJson)    }    @Test fun defaultFinalizerPersistsVersionedEstimateAndKeepsCompletedSummary() {        var row = recorded()        val repository = sessions()        val heights = listOf(101.0, 101.0, 106.0, 106.0, 105.0, 105.0, 111.0, 111.0)        for (i in 2L..8L) {            val millis = 1_790_000_000_000L + i * 5000            val point = sample(row.id, i).copy(altitudeM = heights[(i - 1).toInt()],                elapsedRealtimeNanos = i * 5_000_000_000L, capturedAtMsUtc = millis, receivedAtMsUtc = millis + 50)            assertEquals(SampleDecisionStatus.ACCEPTED,                repository.appendCheckpoint(row.id, row.revision, point, SampleQualityPolicy()).status)            row = db.sessions().session(row.id)!!        }        val recorder = RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {})        recorder.complete(row.id, row.revision)        val payload = db.imports().summary(row.id).payloadJson        val summary = SummaryCodec.decode(payload)        assertEquals(RECORDED_ELEVATION_ANALYZER_VERSION, summary.analyzerVersion)        assertEquals(10.0, summary.metrics.getValue("elevation_gain").value!!, 1e-8)        assertEquals("estimated", summary.metrics.getValue("elevation_gain").quality)        recorder.complete(row.id, row.revision)        assertEquals(payload, db.imports().summary(row.id).payloadJson)        assertEquals(8, summary.pointCount)    }
    @get:Rule val temp = TemporaryFolder()
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private val context get() = RuntimeEnvironment.getApplication()
    private val databaseName = "finalize-${UUID.randomUUID()}.db"
    private val clock = Clock.fixed(Instant.parse("2026-09-24T10:00:00Z"), ZoneOffset.UTC)
    private fun openDb() = Room.databaseBuilder(context, ImportDatabase::class.java, databaseName)
        .addMigrations(ImportDatabase.MIGRATION_1_2, ImportDatabase.MIGRATION_2_3).allowMainThreadQueries().build()
    private fun sessions() = ActiveSessionRepository(db, root, clock, syncDirectory = {})
    private fun finalizer(boundary: (FinalizationBoundary) -> Unit = {},
        analyze: (Track) -> TrackSummary = { TrackAnalyzer().analyze(it) },
        syncDirectory: (File) -> Unit = {}) =
        RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = syncDirectory, boundary = boundary, analyze = analyze)
    private fun sample(id: String, sequence: Long, segment: Int = 0, elapsed: Long = sequence * 1_000_000_000,
        time: Long = 1_790_000_000_000 + sequence * 1000) =
        RecordedSample(id, sequence, segment, 30.0, 120.0 + sequence / 10_000.0, time,
            elapsed, "gps", 5.0, 100.0 + sequence, null, time + 50)

    @Before fun setup() { root = temp.newFolder("private"); db = openDb() }
    @After fun teardown() { db.close(); context.deleteDatabase(databaseName) }

    private fun recorded(twoSegments: Boolean = false): ActiveSessionRow {
        val id = UUID.randomUUID().toString()
        val repository = sessions()
        val recording = repository.beginRecording(id, repository.start(id).revision)
        repository.appendCheckpoint(id, recording.revision, sample(id, 1), SampleQualityPolicy())
        var row = db.sessions().session(id)!!
        if (twoSegments) {
            row = repository.pause(id, row.revision)
            row = repository.resume(id, row.revision)
            repository.appendCheckpoint(id, row.revision, sample(id, 2, 1, 100), SampleQualityPolicy())
            row = db.sessions().session(id)!!
        }
        return row
    }

    @Test fun savedReferenceKeepsOriginals() {
        val testDbPath = context.getDatabasePath(databaseName).absolutePath
        println("DB_PATH_LENGTH=" + testDbPath.length)
        println("LONG_METHOD_EQUIVALENT_PATH_LENGTH=" + testDbPath.replace("savedReferenceKeepsOriginals",
            "completedRecordingReadbackSuppliesFollowingReferenceWithoutChangingOriginals").length)
        var row = recorded()
        val repository = sessions()
        for (i in 2L..3L) {
            val millis = 1_790_000_000_000L + 1000 + (i-1)*5000
            val point = sample(row.id, i).copy(longitudeDeg = 120.0001+(i-1)*0.00001,
                capturedAtMsUtc = millis, receivedAtMsUtc = millis+50,
                elapsedRealtimeNanos = 1_000_000_000L+(i-1)*5_000_000_000L)
            repository.appendCheckpoint(row.id, row.revision, point, SampleQualityPolicy())
            row = db.sessions().session(row.id)!!
        }
        val activity = finalizer().complete(row.id,row.revision)
        val asset = db.imports().asset(activity.assetId)
        val file = File(root,asset.relativePath)
        val bytes = file.readBytes()
        val completed = db.sessions().session(row.id)
        val summary = db.imports().summary(activity.summaryId)
        val library = GpxRepository(db,PrivateTrackFiles(root,syncDirectory = {}),clock)
        val saved = library.history().single { it.activity.id == activity.id }
        val loaded = library.loadTrack(saved) as SavedTrackLoadResult.Loaded
        assertFalse(loaded.recoveryDisplayUnavailable)
        val reference = checkNotNull(loaded.recordedProjection?.followingTrack)
        assertEquals(3,reference.pointCount)
        assertEquals(loaded.track.segments.flatMap { it.points }.map { it.coordinate },
            reference.segments.flatMap { it.points }.map { it.coordinate })
        assertArrayEquals(bytes,file.readBytes())
        assertEquals(completed,db.sessions().session(row.id))
        assertEquals(activity,db.imports().activityOrNull(activity.id))
        assertEquals(asset,db.imports().asset(asset.id))
        assertEquals(summary,db.imports().summary(summary.id))
    }

    @Test fun completesAndReleasesSlot() {
        val row = recorded(twoSegments = true)
        val activity = finalizer().complete(row.id, row.revision)
        assertEquals(row.id, activity.id)
        assertEquals("gps_recording", activity.origin)
        assertEquals("source_time", activity.dateSource)
        val completed = db.sessions().session(row.id)!!
        assertEquals("completed", completed.state)
        assertNull(completed.activeSlot)
        val asset = db.imports().asset(row.id)
        assertEquals("recorded_final_gpx", asset.kind)
        assertEquals("device_gps", asset.sourceKind)
        assertEquals("tracks/recorded/${row.id}.gpx", asset.relativePath)
        assertNull(db.imports().receipt(row.id))
        val file = File(root, asset.relativePath)
        assertTrue(PrivateTrackFiles(root, syncDirectory = {}).verify(file, asset.sha256, asset.byteSize))
        val parsed = file.inputStream().use { GpxImporter().parse(it, CoordinateSystem.WGS84) }
        assertEquals(2, parsed.track.pointCount)
        assertEquals(2, parsed.track.segments.size)
        val summary = SummaryCodec.decode(db.imports().summary(row.id).payloadJson)
        assertEquals(asset.sha256, summary.inputSha256)
        assertEquals(RECORDED_GPX_MATERIALIZER_VERSION, summary.parserVersion)
        assertEquals(2, summary.pointCount)
        val library = GpxRepository(db, PrivateTrackFiles(root, syncDirectory = {}), clock)
        assertEquals(0, library.recover().pending)
        assertEquals("ready", db.imports().asset(row.id).state)
        assertEquals(row.id, library.history().single().activity.id)
        assertEquals(activity, finalizer().complete(row.id, row.revision))
        assertEquals(1, db.imports().activities().size)
        assertEquals("starting", sessions().start(UUID.randomUUID().toString()).state)
    }

    @Test fun multiPointRecordSurvivesReopen() {
        val id = UUID.randomUUID().toString()
        var row = sessions().beginRecording(id, sessions().start(id).revision)
        for (sequence in 1L..3L) {
            assertEquals(SampleDecisionStatus.ACCEPTED,
                sessions().appendCheckpoint(id, row.revision, sample(id, sequence), SampleQualityPolicy()).status)
            row = db.sessions().session(id)!!
        }
        row = sessions().pause(id, row.revision)
        val paused = row
        assertThrows(CheckpointConflictException::class.java) {
            sessions().appendCheckpoint(id, paused.revision, sample(id, 4), SampleQualityPolicy())
        }
        assertEquals(3L, db.sessions().session(id)!!.durablePointCount)

        db.close()
        db = openDb()
        assertEquals(paused, db.sessions().session(id))
        row = sessions().resume(id, paused.revision)
        assertEquals(1, row.currentSegmentNo)
        for (sequence in 4L..6L) {
            // A large displacement during the pause must not become a recorded connecting leg.
            val point = sample(id, sequence, segment = 1,
                time = 1_790_000_000_000 + 60_000 + sequence * 1000)
                .copy(longitudeDeg = 120.1 + sequence / 10_000.0)
            assertEquals(SampleDecisionStatus.ACCEPTED,
                sessions().appendCheckpoint(id, row.revision, point, SampleQualityPolicy()).status)
            row = db.sessions().session(id)!!
        }
        val activity = finalizer().complete(id, row.revision)
        val asset = db.imports().asset(id)
        val gpxBytes = File(root, asset.relativePath).readBytes()
        assertNull(db.sessions().active())

        db.close()
        db = openDb()
        val library = GpxRepository(db, PrivateTrackFiles(root, syncDirectory = {}), clock)
        assertEquals(0, library.recover().pending)
        val saved = library.history().single()
        assertEquals(activity, saved.activity)
        assertEquals(6, saved.summary.pointCount)
        assertEquals(65.0, saved.summary.metrics.getValue("total_time").value!!, 0.001)
        assertTrue(saved.summary.metrics.getValue("distance").value!! in 30.0..50.0)
        val loaded = library.loadTrack(saved) as SavedTrackLoadResult.Loaded
        assertEquals(listOf(3, 3), loaded.track.segments.map { it.points.size })
        val points = loaded.track.segments.flatMap { it.points }
        assertEquals((1L..6L).map { sequence ->
            if (sequence <= 3) 120.0 + sequence / 10_000.0 else 120.1 + sequence / 10_000.0
        }, points.map { it.coordinate.longitudeDeg })
        assertArrayEquals(gpxBytes, File(root, asset.relativePath).readBytes())
        assertEquals(activity, finalizer().complete(id, row.revision))
        assertEquals(1, library.history().size)
    }

    private fun interruptedAt(target: FinalizationBoundary) {
        val row = recorded()
        val file = File(root, "tracks/recorded/${row.id}.gpx")
        val manifest = File(root, "sessions/${row.id}/finalize.manifest")
        assertThrows(IllegalStateException::class.java) {
            finalizer(boundary = { if (it == target) throw IllegalStateException("simulated interruption") })
                .complete(row.id, row.revision)
        }
        assertEquals("finalizing", db.sessions().session(row.id)!!.state)
        assertTrue(db.imports().activities().isEmpty())
        assertEquals(target >= FinalizationBoundary.MANIFEST_SAVED, manifest.exists())
        assertEquals(target >= FinalizationBoundary.FILE_PUBLISHED, file.exists())
        db.close()
        db = openDb()
        assertEquals(FinalizationRecoveryReport(1, 0), finalizer().recoverFinalizations())
        assertEquals("completed", db.sessions().session(row.id)!!.state)
        assertEquals(1, db.imports().activities().size)
        assertEquals(row.id, finalizer().complete(row.id, row.revision).id)
        assertEquals(0, finalizer().recoverFinalizations().pending)
    }

    @Test fun retryAfterIntent() = interruptedAt(FinalizationBoundary.FINALIZING_SAVED)
    @Test fun retryAfterManifest() = interruptedAt(FinalizationBoundary.MANIFEST_SAVED)
    @Test fun retryAfterFile() = interruptedAt(FinalizationBoundary.FILE_PUBLISHED)
    @Test fun retryAfterRows() = interruptedAt(FinalizationBoundary.ROWS_INSERTED)

    @Test fun manifestSyncFailureStaysPending() = persistentSyncFailure(manifestFailure = true)
    @Test fun publishedSyncFailureStaysPending() = persistentSyncFailure(manifestFailure = false)

    private fun persistentSyncFailure(manifestFailure: Boolean) {
        val oldRow = recorded(twoSegments = true)
        val oldActivity = finalizer().complete(oldRow.id, oldRow.revision)
        val oldAsset = db.imports().asset(oldRow.id)
        val oldSummary = db.imports().summary(oldRow.id)
        val oldBytes = File(root, oldAsset.relativePath).readBytes()
        val row = recorded(twoSegments = true)
        val journal = File(root, row.journalRelativePath)
        val journalBytes = journal.readBytes()
        val manifest = File(root, "sessions/${row.id}/finalize.manifest")
        val file = File(root, "tracks/recorded/${row.id}.gpx")
        val target = if (manifestFailure) manifest else file
        val directory = target.parentFile!!
        val failingSync: (File) -> Unit = { synced ->
            if (synced == directory && target.isFile) throw java.io.IOException("fixture directory sync failure")
        }
        assertThrows(java.io.IOException::class.java) {
            finalizer(syncDirectory = failingSync).complete(row.id, row.revision)
        }
        val pendingRow = db.sessions().session(row.id)!!
        assertEquals("finalizing", pendingRow.state)
        assertEquals("primary", pendingRow.activeSlot)
        assertEquals(row.durableSequence, pendingRow.durableSequence)
        assertEquals(row.durablePointCount, pendingRow.durablePointCount)
        assertTrue(manifest.isFile)
        assertEquals(!manifestFailure, file.isFile)
        val manifestBytes = manifest.readBytes()
        val publishedBytes = file.takeIf { it.isFile }?.readBytes()

        db.close()
        db = openDb()
        assertEquals(FinalizationRecoveryReport(0, 1), finalizer(syncDirectory = failingSync).recoverFinalizations())
        assertEquals(pendingRow, db.sessions().session(row.id))
        assertNull(db.imports().activityOrNull(row.id))
        assertNull(db.imports().assetOrNull(row.id))
        assertNull(db.imports().summaryOrNull(row.id))
        assertArrayEquals(journalBytes, journal.readBytes())
        assertArrayEquals(manifestBytes, manifest.readBytes())
        if (publishedBytes != null) assertArrayEquals(publishedBytes, file.readBytes())
        assertEquals(oldActivity, db.imports().activity(oldRow.id))
        assertEquals(oldAsset, db.imports().asset(oldRow.id))
        assertEquals(oldSummary, db.imports().summary(oldRow.id))
        assertArrayEquals(oldBytes, File(root, oldAsset.relativePath).readBytes())

        // Once directory syncing is available again, the same durable intent completes exactly once.
        assertEquals(FinalizationRecoveryReport(1, 0), finalizer().recoverFinalizations())
        assertEquals("completed", db.sessions().session(row.id)!!.state)
        assertNull(db.sessions().active())
        val saved = db.imports().activity(row.id)
        val asset = db.imports().asset(row.id)
        assertEquals(2, SummaryCodec.decode(db.imports().summary(row.id).payloadJson).pointCount)
        assertTrue(PrivateTrackFiles(root, syncDirectory = {}).verify(file, asset.sha256, asset.byteSize))
        assertArrayEquals(journalBytes, journal.readBytes())
        assertArrayEquals(manifestBytes, manifest.readBytes())
        db.close()
        db = openDb()
        assertEquals(saved, finalizer().complete(row.id, row.revision))
        assertEquals(2, db.imports().activities().size)
        assertEquals(FinalizationRecoveryReport(0, 0), finalizer().recoverFinalizations())
        assertArrayEquals(oldBytes, File(root, oldAsset.relativePath).readBytes())
    }

    @Test fun rejectsUnconfirmedAndDamagedJournal() {
        val row = recorded()
        val journal = SessionJournal(root, row.id, createIfMissing = false)
        journal.append(sample(row.id, 2), SampleQualityPolicy())
        assertThrows(JournalNeedsRecoveryException::class.java) { finalizer().complete(row.id, row.revision) }
        assertEquals("recording", db.sessions().session(row.id)!!.state)
        RandomAccessFile(journal.file, "rw").use { it.setLength(it.length() - 1) }
        assertThrows(JournalNeedsRecoveryException::class.java) { finalizer().complete(row.id, row.revision) }
        assertFalse(File(root, "tracks/recorded/${row.id}.gpx").exists())
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun rejectsEmptyAndStaleRequests() {
        val id = UUID.randomUUID().toString()
        val recording = sessions().beginRecording(id, sessions().start(id).revision)
        assertThrows(JournalNeedsRecoveryException::class.java) { finalizer().complete(id, recording.revision) }
        val row = db.sessions().session(id)!!
        sessions().appendCheckpoint(id, row.revision, sample(id, 1), SampleQualityPolicy())
        assertThrows(CheckpointConflictException::class.java) { finalizer().complete(id, row.revision) }
        assertEquals("recording", db.sessions().session(id)!!.state)
    }

    @Test fun analysisFailureStillArchivesUnknownMetrics() {
        val row = recorded()
        finalizer(analyze = { throw IllegalArgumentException("analyzer unavailable") }).complete(row.id, row.revision)
        val summary = SummaryCodec.decode(db.imports().summary(row.id).payloadJson)
        assertEquals(SummaryStatus.CALCULATION_FAILED, summary.status)
        assertEquals(MetricStatus.MISSING, summary.metrics.getValue("distance").status)
        assertEquals("completed", db.sessions().session(row.id)!!.state)
    }

    @Test fun corruptPublishedFileIsNeverOverwritten() {
        val row = recorded()
        assertThrows(IllegalStateException::class.java) {
            finalizer(boundary = { if (it == FinalizationBoundary.FILE_PUBLISHED) throw IllegalStateException() })
                .complete(row.id, row.revision)
        }
        val file = File(root, "tracks/recorded/${row.id}.gpx")
        file.appendText("corruption")
        val bytes = file.readBytes()
        assertThrows(IntegrityException::class.java) { finalizer().complete(row.id, row.revision) }
        assertArrayEquals(bytes, file.readBytes())
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun publishedFileCanCommitWithoutJournal() {
        val row = recorded()
        assertThrows(IllegalStateException::class.java) {
            finalizer(boundary = { if (it == FinalizationBoundary.FILE_PUBLISHED) throw IllegalStateException() })
                .complete(row.id, row.revision)
        }
        val journal = File(root, "sessions/${row.id}/track.journal")
        assertTrue(journal.delete())
        assertEquals(FinalizationRecoveryReport(1, 0), finalizer().recoverFinalizations())
        assertEquals("completed", db.sessions().session(row.id)!!.state)
        assertFalse(journal.exists())
    }

    @Test fun corruptManifestRetainsIntent() {
        val row = recorded()
        assertThrows(IllegalStateException::class.java) {
            finalizer(boundary = { if (it == FinalizationBoundary.MANIFEST_SAVED) throw IllegalStateException() })
                .complete(row.id, row.revision)
        }
        val manifest = File(root, "sessions/${row.id}/finalize.manifest")
        manifest.appendText("broken")
        val original = manifest.readBytes()
        assertThrows(IntegrityException::class.java) { finalizer().complete(row.id, row.revision) }
        assertArrayEquals(original, manifest.readBytes())
        assertEquals("finalizing", db.sessions().session(row.id)!!.state)
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun reversedDeviceClockLeavesTimeUnknown() {
        val row = recorded()
        sessions().appendCheckpoint(row.id, row.revision,
            sample(row.id, 2, time = 1_789_999_000_000), SampleQualityPolicy())
        val current = db.sessions().session(row.id)!!
        val activity = finalizer().complete(row.id, current.revision)
        assertEquals("recorded_on", activity.dateSource)
        assertEquals("unknown", activity.timePrecision)
        assertNull(activity.startedAtMs)
        assertNull(activity.endedAtMs)
        val summary = SummaryCodec.decode(db.imports().summary(row.id).payloadJson)
        assertEquals(MetricStatus.MISSING, summary.metrics.getValue("total_time").status)
    }
}
