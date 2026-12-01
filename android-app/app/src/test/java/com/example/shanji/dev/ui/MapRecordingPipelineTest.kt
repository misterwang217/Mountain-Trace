package com.example.shanji.dev.ui

import android.app.Application
import android.content.*
import android.os.Handler
import java.util.concurrent.CountDownLatch
import com.example.shanji.dev.recording.*
import android.graphics.Bitmap
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.ui.map.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real file repository -> RecordViewModel reader -> map projection/history. Broadcasts and location are simulated; no SDK/service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapRecordingPipelineTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var db: ImportDatabase
    private lateinit var databaseFile: File
    private lateinit var root: File
    private lateinit var files: PrivateTrackFiles
    private lateinit var photoFiles: ActivityPhotoFiles
    private lateinit var baseline: List<SavedActivity>
    private lateinit var originalBytes: Map<String, ByteArray>
    private lateinit var summaries: Map<String, SummaryRow>
    private lateinit var photo: ActivityPhotoRow
    private lateinit var photoBytes: ByteArray
    private lateinit var session: ActiveSessionRow
    private lateinit var sessions: ActiveSessionRepository
    private lateinit var record: RecordViewModel
    private lateinit var recordExecutor: ExecutorService
    private val progressReadKeys = Collections.synchronizedList(mutableListOf<SavedTrackCheckpointKey>())
    private var progressReadHook: ((SavedTrackCheckpointKey) -> Unit)? = null
    private lateinit var context: CommandContext
    private lateinit var journalBytes: ByteArray
    private var finalizedActivity: ActivityRow? = null
    private lateinit var model: MapViewModel
    private lateinit var executor: ExecutorService
    private lateinit var source: FakeSource
    private val store = ViewModelStore()
    private val previousLocals = LinkedHashMap<String, Any?>()
    private val clock = Clock.fixed(Instant.parse("2026-10-03T00:00:00Z"), ZoneOffset.UTC)
    private val sessionId = "00000000-0000-0000-0000-000000000001"
    private val fix = MapLocationFix(Wgs84Coordinate(31.2, 121.4), 12f, false)

    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        root = temp.newFolder("private")
        databaseFile = File(temp.root, "map-location.db")
        db = openDb()
        files = PrivateTrackFiles(root, syncDirectory = {})
        photoFiles = ActivityPhotoFiles(root, syncDirectory = {})
        val repository = GpxRepository(db, files, clock, ZoneOffset.UTC)
        listOf("single_point.gpx", "normal_multitrack_multisegment.gpx").forEach { name ->
            val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
            repository.importGpx(UUID.randomUUID().toString(), { bytes.inputStream() }, name, CoordinateSystem.WGS84)
        }
        baseline = repository.history()
        originalBytes = baseline.associate { it.asset.id to checkNotNull(files.storedFile(it.asset)).readBytes() }
        summaries = baseline.associate { it.activity.summaryId to db.imports().summary(it.activity.summaryId) }
        val encoded = ByteArrayOutputStream().also { output ->
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { bitmap.recycle() }
        }.toByteArray()
        val photos = ActivityPhotoRepository(db, photoFiles, clock)
        val attached = photos.attachPhoto(baseline[0].activity.id, "image/png") { encoded.inputStream() }
        assertTrue(photos.savePhotoCaption(attached.activityId, attached.id, null, "preserve-caption"))
        photo = checkNotNull(db.imports().activityPhoto(attached.id))
        photoBytes = checkNotNull(photoFiles.resolveVerified(photo)).readBytes()
        sessions = ActiveSessionRepository(db, root, clock, syncDirectory = {})
        var row = sessions.beginRecording(sessionId, sessions.start(sessionId).revision)
        for (sequence in 1L..2L) {
            val sample = RecordedSample(sessionId, sequence, 0, 30.0, 120.0 + sequence / 10_000.0,
                1_790_000_000_000 + sequence * 1000, sequence * 1_000_000_000,
                "gps", 5.0, 100.0, null, 1_790_000_000_050 + sequence * 1000)
            assertEquals(SampleDecisionStatus.ACCEPTED,
                sessions.appendCheckpoint(sessionId, row.revision, sample, SampleQualityPolicy()).status)
            row = db.sessions().session(sessionId)!!
        }
        session = row
        journalBytes = File(root, session.journalRelativePath).readBytes()
        synchronized(LocalImports) {
            mapOf("database" to db, "repository" to repository).forEach { (name, value) ->
                val field = LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }
                previousLocals[name] = field.get(null)
                field.set(null, value)
            }
        }
        source = FakeSource()
        // This seam supplies external SDK readiness, never a location result or expected VM state.
        model = MapViewModel(app, source, MapScreenState(hasKey = true, consentAccepted = true, mapReady = true))
        store.put("map", model)
        executor = MapViewModel::class.java.getDeclaredField("executor").apply { isAccessible = true }.get(model) as ExecutorService
        model.onMapVisible()
        model.onMapForeground(true)
        model.onSurfaceReady()
        model.selectActivity(baseline[0])
        executor.submit {}.get(20, TimeUnit.SECONDS)
        idle()
        assertEquals(baseline[0].activity.id, model.state.selectedActivityId)
        assertNotNull(model.state.trackOutline)
        assertNotNull(model.state.displayTrack)
        assertTrue(source.callbacks.isEmpty())
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        context = CommandContext(app)
        record = RecordViewModel(app) { key ->
            progressReadKeys += key
            progressReadHook?.invoke(key)
            sessions.readConfirmedProgressSnapshot(key.sessionId, key.durableSequence, key.savedPointCount)
        }
        RecordViewModel::class.java.getDeclaredField("activeSessionRepository").apply { isAccessible = true }.set(record, sessions)
        recordExecutor = RecordViewModel::class.java.getDeclaredField("sketchExecutor").apply { isAccessible = true }.get(record) as ExecutorService
        store.put("record", record)
        record.observeWhileVisible(context)
        postRecord(RecordingStatus.RECORDING)
        drainRecord()
        assertEquals(SavedTrackSketchStatus.AVAILABLE, record.state.savedTrackSketch!!.status)
    }

    @After fun teardown() {
        try {
            store.clear()
            if (::executor.isInitialized) assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            if (::recordExecutor.isInitialized) assertTrue(recordExecutor.awaitTermination(20, TimeUnit.SECONDS))
            idle()
        } finally {
            synchronized(LocalImports) {
                previousLocals.forEach { (name, value) ->
                    LocalImports.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(null, value)
                }
            }
            if (::db.isInitialized) db.close()
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun request() {
        val before = source.callbacks.size
        assertFalse(model.requestCurrentLocation())
        assertEquals(before + 1, source.callbacks.size)
        assertTrue(model.state.locating)
    }
    private fun assertRowsAndBytes() {
        val history = GpxRepository(db, files, clock, ZoneOffset.UTC).history()
        val expectedIds = baseline.map { it.activity.id }.toSet() + listOfNotNull(finalizedActivity?.id)
        assertEquals(expectedIds.size, history.size)
        assertEquals(expectedIds, history.map { it.activity.id }.toSet())
        assertEquals(baseline, history.filter { current -> baseline.any { it.activity.id == current.activity.id } })
        finalizedActivity?.let { assertEquals(it, history.single { saved -> saved.activity.id == it.id }.activity) }
        baseline.forEach {
            assertEquals(it.asset, db.imports().asset(it.asset.id))
            assertEquals(it.activity, db.imports().activity(it.activity.id))
            assertEquals(summaries.getValue(it.activity.summaryId), db.imports().summary(it.activity.summaryId))
            assertArrayEquals(originalBytes.getValue(it.asset.id), checkNotNull(files.storedFile(it.asset)).readBytes())
        }
        assertEquals(listOf(photo), db.imports().activityPhotos(photo.activityId))
        assertArrayEquals(photoBytes, checkNotNull(photoFiles.resolveVerified(photo)).readBytes())
        assertEquals(session, db.sessions().session(sessionId))
        if (session.activeSlot == "primary") assertEquals(session, db.sessions().active()) else assertNull(db.sessions().active())
        assertArrayEquals(journalBytes, File(root, session.journalRelativePath).readBytes())
        assertTrue(db.imports().pendingImports().isEmpty())
    }
    private fun assertReopened() {
        assertRowsAndBytes()
        db.close()
        db = openDb()
        assertRowsAndBytes()
    }

    private fun captureSession() {
        session = checkNotNull(db.sessions().session(sessionId))
        journalBytes = File(root, session.journalRelativePath).readBytes()
    }
    private fun stateReceiver() = context.receivers.entries.single { it.value.hasAction(RecordingServiceState.ACTION_STATE_CHANGED) }.key
    private fun serviceState(status: RecordingStatus): RecordingServiceState {
        val row = checkNotNull(db.sessions().session(sessionId))
        return RecordingServiceState(sessionId, status, durableSequence = row.durableSequence,
            durablePointCount = row.durablePointCount, segmentIndex = row.currentSegmentNo)
    }
    private fun postRecord(status: RecordingStatus) {
        stateReceiver().onReceive(context, serviceState(status).toBroadcastIntent(context))
    }
    private fun drainRecord() { idle(); recordExecutor.submit {}.get(20, TimeUnit.SECONDS); idle() }
    private fun current() = mapStateForCurrentRecording(model.state, record.state)
    private fun append(sequence: Long, segment: Int) {
        val row = checkNotNull(db.sessions().session(sessionId))
        val sample = RecordedSample(sessionId, sequence, segment, 30.0, 120.0 + sequence / 10_000.0,
            1_790_000_000_000 + sequence * 1000, sequence * 1_000_000_000,
            "gps", 5.0, 100.0, null, 1_790_000_000_050 + sequence * 1000)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            sessions.appendCheckpoint(sessionId, row.revision, sample, SampleQualityPolicy()).status)
        captureSession()
    }

    private fun fitRecreatedSurface(state: MapScreenState): Long {
        assertNotNull(state.displayTrack)
        assertNull(state.locationFix)
        assertTrue(state.locationRequestId > state.routeCameraRequestId)
        val decision = mapCameraDecision(true, false, true, false,
            state.routeCameraRequestId, state.locationRequestId, -1)
        assertEquals(MapCameraIntent.ROUTE, decision.intent)
        val view = android.widget.FrameLayout(app).apply { layout(0, 0, 300, 400) }
        val scheduler = MapCameraScheduler(view)
        var moves = 0
        var consumed = -1L
        try {
            scheduler.ready(); scheduler.resume()
            scheduler.submit(decision.intent, { moves++; true }, { consumed = decision.consumedId })
            assertEquals(-1L, consumed)
            idle()
            assertEquals(1, moves)
            assertEquals(state.locationRequestId, consumed)
            scheduler.ready(); scheduler.resume()
            idle()
            assertEquals(1, moves)
        } finally { scheduler.destroy() }
        return consumed
    }

    @Test fun recoveryDisplayWithholdsOnlyDrawingWhileFinalGpxKeepsEveryDurablePoint() {
        verifyRecoveryDisplay(listOf(Triple(3L,160L,120.006), Triple(4L,225L,120.0003), Triple(5L,230L,120.0004)))
    }

    @Test fun continuousSpikeCurrentAndHistoryAgreeWhileJournalAndFinalGpxKeepRawPoint() {
        verifyRecoveryDisplay(listOf(Triple(3L,7L,120.006), Triple(4L,12L,120.0003), Triple(5L,17L,120.0004)))
    }

    private fun verifyRecoveryDisplay(points: List<Triple<Long,Long,Double>>) {
        for ((sequence, seconds, longitude) in points) {
            val row = db.sessions().session(sessionId)!!
            val point = RecordedSample(sessionId, sequence, 0, 30.0, longitude,
                1_790_000_000_000 + seconds * 1000, seconds * 1_000_000_000,
                "gps", 5.0, 100.0, null, 1_790_000_000_000 + seconds * 1000)
            assertEquals(SampleDecisionStatus.ACCEPTED,
                sessions.appendCheckpoint(sessionId, row.revision, point, HikingRecordingQualityPolicy.create()).status)
        }
        captureSession()
        val retainedBytes = journalBytes.copyOf()
        postRecord(RecordingStatus.RECORDING); drainRecord()
        val outline = current().trackOutline!!
        assertEquals(5, outline.sourcePointCount)
        assertEquals(4, outline.displayPointCount)
        assertEquals(1, outline.recoveryUnconfirmedPointCount)
        val distanceAudit = checkNotNull(outline.recordedDistanceAudit)
        assertEquals(4, distanceAudit.totalConnectionCount)
        assertEquals(2, distanceAudit.uncertainConnectionCount)
        assertTrue(distanceAudit.uncertainDistanceM > 1000)
        assertEquals(distanceAudit, current().displayTrack!!.recordedDistanceAudit)
        assertEquals(distanceAudit, record.state.savedTrackSketch!!.outline!!.recordedDistanceAudit)
        val saved = (sessions.readConfirmedProgressSnapshot(sessionId, 5, 5) as
            ConfirmedProgressSnapshotResult.Available).snapshot.samples
        assertEquals(5, saved.size)
        assertEquals(120.006, saved[2].longitudeDeg, 0.0)
        val newReader = ActiveSessionRepository(db, root, clock, syncDirectory = {})
        val reread = (newReader.readConfirmedProgressSnapshot(sessionId, 5, 5) as
            ConfirmedProgressSnapshotResult.Available).snapshot.samples
        assertEquals(saved, reread)
        assertEquals(RecordedTrackProjector.project(saved, confirmSegmentStarts = true),
            RecordedTrackProjector.project(reread, confirmSegmentStarts = true))
        sessions.pause(sessionId, session.revision); captureSession()
        val completed = RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {})
            .complete(sessionId, session.revision)
        finalizedActivity = completed; captureSession()
        assertArrayEquals(retainedBytes, journalBytes)
        val finalBytes = files.storedFile(db.imports().asset(completed.assetId))!!.readBytes()
        val xml = finalBytes.toString(Charsets.UTF_8)
        assertEquals(5, xml.split("<trkpt ").size - 1)
        assertTrue(xml.contains("120.006"))
        val repository = GpxRepository(db, files, clock, ZoneOffset.UTC)
        val activity = repository.history().single { it.activity.id == completed.id }
        val loaded = repository.loadTrack(activity) as SavedTrackLoadResult.Loaded
        assertEquals(RecordedTrackProjector.project(saved, confirmSegmentStarts = true), loaded.recordedProjection)
        assertEquals(distanceAudit, loaded.recordedProjection!!.outline.recordedDistanceAudit)
        assertEquals(loaded.recordedProjection!!.distance.value!!, distanceAudit.totalDistanceM, 1e-8)
        assertEquals(activity.summary.metrics.getValue("distance"), loaded.recordedProjection!!.distance)
        assertFalse(loaded.recoveryDisplayUnavailable)
        model.selectActivity(activity); executor.submit {}.get(20, TimeUnit.SECONDS); idle()
        assertEquals(4, model.state.displayTrack!!.displayPointCount)
        assertEquals(1, model.state.displayTrack!!.recoveryUnconfirmedPointCount)
        assertEquals(5, model.state.displayTrack!!.sourcePointCount)
        assertEquals(distanceAudit, model.state.trackOutline!!.recordedDistanceAudit)
        assertEquals(distanceAudit, model.state.displayTrack!!.recordedDistanceAudit)
        assertReopened()
        val reopened = GpxRepository(db, files, clock, ZoneOffset.UTC)
        val reopenedActivity = reopened.history().single { it.activity.id == completed.id }
        assertEquals(loaded, reopened.loadTrack(reopenedActivity))
        val journal = File(root, session.journalRelativePath)
        val originalJournal = journal.readBytes()
        try {
            journal.appendBytes(byteArrayOf(1))
            val fallback = reopened.loadTrack(reopenedActivity) as SavedTrackLoadResult.Loaded
            assertNull(fallback.recordedProjection)
            assertTrue(fallback.recoveryDisplayUnavailable)
            assertEquals(loaded.track, fallback.track)
        } finally { journal.writeBytes(originalJournal) }
        val backup = File(root, "temporarily-retained.journal")
        assertTrue(journal.renameTo(backup))
        try {
            val missing = reopened.loadTrack(reopenedActivity) as SavedTrackLoadResult.Loaded
            assertNull(missing.recordedProjection)
            assertTrue(missing.recoveryDisplayUnavailable)
            assertFalse(journal.exists()) // Read never recreates the missing log.
        } finally { assertTrue(backup.renameTo(journal)) }
        // Valid journal with altered coordinates must never substitute for the verified GPX.
        val otherRoot = temp.newFolder("mismatched")
        val otherJournal = SessionJournal(otherRoot, sessionId)
        saved.forEach { point -> otherJournal.append(point.copy(longitudeDeg = point.longitudeDeg + 0.0001),
            SampleQualityPolicy()) }
        try {
            journal.writeBytes(otherJournal.file.readBytes())
            val mismatch = reopened.loadTrack(reopenedActivity) as SavedTrackLoadResult.Loaded
            assertNull(mismatch.recordedProjection)
            assertTrue(mismatch.recoveryDisplayUnavailable)
        } finally { journal.writeBytes(originalJournal) }
        assertArrayEquals(originalJournal, journal.readBytes())
        assertArrayEquals(finalBytes, files.storedFile(db.imports().asset(completed.assetId))!!.readBytes())
    }

    @Test fun returningPageFitsRealSavedRouteAfterClearingNewerPosition() {
        request()
        source.callbacks.single()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        val positioned = model.state
        model.onMapHidden()
        model.onMapVisible(); model.onMapForeground(true); model.onSurfaceReady()
        assertSame(positioned.displayTrack, model.state.displayTrack)
        assertEquals(positioned.locationRequestId, model.state.locationRequestId)
        assertEquals(1, source.callbacks.size)
        fitRecreatedSurface(model.state)
        assertReopened()
    }

    @Test fun recreatedCurrentSurfaceFitsConfirmedRouteOnceThenNewCheckpointDoesNotMoveCamera() {
        model.onTrackSourceChanged()
        request()
        source.callbacks.single()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        model.onSurfaceHidden() // Outline disposal clears the transient position, not its clock.
        model.onSurfaceReady()
        val consumed = fitRecreatedSurface(current())
        append(3, 0)
        postRecord(RecordingStatus.RECORDING)
        drainRecord()
        val updated = current()
        assertEquals(3, updated.displayTrack!!.sourcePointCount)
        val decision = mapCameraDecision(true, false, true, false,
            updated.routeCameraRequestId, updated.locationRequestId, consumed)
        assertEquals(MapCameraIntent.NONE, decision.intent)
        assertFalse(decision.invalidate)
        assertEquals(1, source.callbacks.size)
        assertReopened()
    }

    @Test fun confirmedCurrentRouteCoexistsWithHistoryAndPositionAndPauseFreezesIt() {
        val sketch = record.state.savedTrackSketch!!
        val historical = model.state.displayTrack
        assertEquals(2, current().displayTrack!!.sourcePointCount)
        assertSame(sketch.outline, current().trackOutline)
        assertNull(current().selectedActivityId)
        assertEquals(baseline[0].activity.id, model.state.selectedActivityId)
        model.onTrackSourceChanged()
        request()
        source.callbacks.single()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertSame(fix, current().locationFix)
        assertSame(historical, model.state.displayTrack)
        sessions.pause(sessionId, session.revision)
        captureSession() // This explicit repository change is not attributed to map operations.
        postRecord(RecordingStatus.PAUSED)
        drainRecord()
        assertEquals(RecordPhase.PAUSED, record.state.phase)
        assertSame(sketch, record.state.savedTrackSketch)
        assertSame(sketch.displayTrack, current().displayTrack)
        model.selectActivity(baseline[1])
        executor.submit {}.get(20, TimeUnit.SECONDS)
        idle()
        assertEquals(baseline[1].summary.pointCount, model.state.displayTrack!!.sourcePointCount)
        assertSame(fix, model.state.locationFix)
        assertEquals(2, current().displayTrack!!.sourcePointCount)
        assertReopened()
    }

    @Test fun checkpointLoadingHidesOldHistoryThenRealReaderPublishesLatestSegments() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        recordExecutor.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            append(3, 0)
            postRecord(RecordingStatus.RECORDING)
            idle()
            assertEquals(3L, record.state.checkpoint!!.savedPointCount)
            assertEquals(SavedTrackSketchStatus.LOADING, record.state.savedTrackSketch!!.status)
            assertTrue(current().loadingTrack)
            assertNull(current().displayTrack)
            assertNull(current().trackOutline)
            assertNotNull(model.state.displayTrack) // History is separate, never substituted for current loading.
        } finally { release.countDown() }
        drainRecord()
        assertEquals(3, current().displayTrack!!.sourcePointCount)
        assertEquals(1, current().trackOutline!!.segments.size)
        sessions.pause(sessionId, session.revision)
        captureSession()
        postRecord(RecordingStatus.PAUSED)
        drainRecord()
        val frozen = record.state.savedTrackSketch
        sessions.resume(sessionId, session.revision)
        captureSession()
        append(4, 1)
        postRecord(RecordingStatus.RECORDING)
        drainRecord()
        assertNotSame(frozen, record.state.savedTrackSketch)
        assertEquals(4, current().displayTrack!!.sourcePointCount)
        assertEquals(1, current().displayTrack!!.segments.size)
        assertEquals(listOf(3), current().displayTrack!!.segments.map { it.size })
        assertEquals(1, current().displayTrack!!.recoveryUnconfirmedPointCount)
        append(5, 1); postRecord(RecordingStatus.RECORDING); drainRecord()
        assertEquals(listOf(3, 2), current().displayTrack!!.segments.map { it.size })
        assertEquals(0, current().displayTrack!!.recoveryUnconfirmedPointCount)
        model.onTrackSourceChanged()
        model.selectActivity(baseline[1])
        executor.submit {}.get(20, TimeUnit.SECONDS)
        idle()
        assertEquals(5, current().displayTrack!!.sourcePointCount)
        assertReopened()
    }

    @Test fun blockedRealReaderSkipsMiddleCheckpointAndPublishesOnlyLatestConfirmedRoute() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val initialReads = progressReadKeys.size
        progressReadHook = { key -> if (key.savedPointCount == 3L) {
            entered.countDown(); check(release.await(20, TimeUnit.SECONDS))
        } }
        try {
            append(3, 0); postRecord(RecordingStatus.RECORDING); idle()
            assertTrue(entered.await(20, TimeUnit.SECONDS))
            append(4, 0); postRecord(RecordingStatus.RECORDING); idle()
            append(5, 0); postRecord(RecordingStatus.RECORDING); idle()
            assertEquals(5L, record.state.checkpoint!!.savedPointCount)
            assertTrue(current().loadingTrack)
            assertNull(current().displayTrack)
        } finally { release.countDown() }
        drainRecord()
        assertEquals(listOf(3L, 5L), progressReadKeys.drop(initialReads).map { it.savedPointCount })
        assertEquals(SavedTrackSketchStatus.AVAILABLE, record.state.savedTrackSketch!!.status)
        assertEquals(5, current().displayTrack!!.sourcePointCount)
        assertEquals(5, current().displayTrack!!.displayPointCount)
        assertReopened()
    }

    @Test fun closingViewModelDropsQueuedFileReadAndCannotPublishAfterClose() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val initialReads = progressReadKeys.size
        recordExecutor.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            append(3, 0); postRecord(RecordingStatus.RECORDING); idle()
            assertEquals(SavedTrackSketchStatus.LOADING, record.state.savedTrackSketch!!.status)
            val closingState = record.state
            store.clear()
            release.countDown()
            assertTrue(recordExecutor.awaitTermination(20, TimeUnit.SECONDS))
            idle()
            assertEquals(initialReads, progressReadKeys.size)
            assertEquals(closingState, record.state)
        } finally { release.countDown() }
        assertReopened()
    }

    @Test fun lateObservationAndLocationCannotRestoreOldStateAfterRealFinalization() {
        request()
        source.callbacks.single()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos())) // Queued while the page is being left.
        val oldReceiver = stateReceiver()
        val oldRecording = serviceState(RecordingStatus.RECORDING).toBroadcastIntent(context)
        oldReceiver.onReceive(context, oldRecording)
        model.onMapHidden()
        record.stopObserving()
        idle()
        assertNull(model.state.locationFix)
        assertFalse(model.state.locating)
        sessions.pause(sessionId, session.revision)
        captureSession()
        val completed = recordExecutor.submit<ActivityRow> {
            RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {})
                .complete(sessionId, session.revision)
        }.get(20, TimeUnit.SECONDS)
        finalizedActivity = completed
        captureSession()
        assertEquals("completed", session.state)
        assertNull(session.activeSlot)
        record.observeWhileVisible(context)
        postRecord(RecordingStatus.COMPLETED)
        drainRecord()
        val completedState = record.state
        oldReceiver.onReceive(context, oldRecording) // Actual observer epoch rejects an old receiver callback.
        source.callbacks.single()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertSame(completedState, record.state)
        assertNull(current().displayTrack)
        assertNull(current().trackOutline)
        assertFalse(current().loadingTrack)
        model.onMapVisible(); model.onMapForeground(true); model.onSurfaceReady()
        val saved = GpxRepository(db, files, clock, ZoneOffset.UTC).history().single { it.activity.id == completed.id }
        model.selectActivity(saved)
        executor.submit {}.get(20, TimeUnit.SECONDS)
        idle()
        assertEquals(completed.id, model.state.selectedActivityId)
        assertEquals(2, model.state.displayTrack!!.sourcePointCount)
        val finalAsset = db.imports().asset(completed.assetId)
        val finalBytes = checkNotNull(files.storedFile(finalAsset)).readBytes()
        assertReopened()
        assertEquals(completed, db.imports().activity(completed.id))
        assertArrayEquals(finalBytes, checkNotNull(files.storedFile(finalAsset)).readBytes())
    }

    private class CommandContext(base: Context) : ContextWrapper(base) {
        val receivers = LinkedHashMap<BroadcastReceiver, IntentFilter>()
        val commands = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun startService(service: Intent): ComponentName? { commands += Intent(service); return service.component }
        override fun startForegroundService(service: Intent): ComponentName? { commands += Intent(service); return service.component }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? =
            super.registerReceiver(receiver, filter).also { if (receiver != null) receivers[receiver] = filter }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? =
            super.registerReceiver(receiver, filter, flags).also { if (receiver != null) receivers[receiver] = filter }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?, scheduler: Handler?): Intent? =
            super.registerReceiver(receiver, filter, permission, scheduler).also { if (receiver != null) receivers[receiver] = filter }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?, scheduler: Handler?, flags: Int): Intent? =
            super.registerReceiver(receiver, filter, permission, scheduler, flags).also { if (receiver != null) receivers[receiver] = filter }
        override fun unregisterReceiver(receiver: BroadcastReceiver) { super.unregisterReceiver(receiver); receivers.remove(receiver) }
    }

    private class FakeSource : MapLocationSource {
        val callbacks = mutableListOf<(MapLocationResult) -> Unit>()
        var cancellations = 0
        override fun access() = MapLocationAccess(precise = true, approximate = false, enabled = true)
        override fun request(callback: (MapLocationResult) -> Unit) { callbacks += callback }
        override fun cancel() { cancellations++ }
    }
}
