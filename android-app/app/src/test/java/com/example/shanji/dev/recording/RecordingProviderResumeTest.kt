package com.example.shanji.dev.recording

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual service/provider callback and explicit resume; synthetic locations, no device/network access. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingProviderResumeTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var service: RecordingLocationService
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var sessions: ActiveSessionRepository
    private lateinit var writer: ExecutorService
    private lateinit var diagnosticDispatcher: SamplingDiagnosticDispatcher
    private val id = "00000000-0000-0000-0000-000000000088"
    private var commandId = 0
    private lateinit var files: PrivateTrackFiles
    private lateinit var oldActivity: SavedActivity
    private lateinit var oldBytes: ByteArray
    private lateinit var oldSummaryRow: SummaryRow
    private val databaseFile get() = File(temp.root, "provider-resume.db")
    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()
    private fun library() = GpxRepository(db, files)
    private fun field(name: String) = RecordingLocationService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun listener() = field("locationListener").get(service) as LocationListener
    private fun state() = field("currentState").get(service) as RecordingServiceState
    private fun row() = checkNotNull(db.sessions().session(id))
    private fun journal() = File(root, row().journalRelativePath).readBytes()
    private fun drain(diagnostics: Boolean = true) {
        repeat(2) {
            writer.submit {}.get(20, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
        if (diagnostics) diagnosticDispatcher.executor.submit {}.get(20, TimeUnit.SECONDS)
    }
    private fun command(action: () -> Unit) {
        action()
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
        drain()
    }
    private fun emit(number: Int, reportedAccuracy: Float? = 8f, mock: Boolean = false, future: Boolean = false,
        diagnostics: Boolean = true) {
        tick()
        listener().onLocationChanged(Location("gps").apply {
            latitude = if (number == 2) 30.02 else 30.0
            longitude = 120.0 + number / 1000.0
            if (reportedAccuracy != null) accuracy = reportedAccuracy
            time = 1_790_000_000_000L + number * 1000
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() + if (future) 1_000_000_000L else 0L
            if (mock) javaClass.getDeclaredMethod("setIsFromMockProvider", Boolean::class.javaPrimitiveType).invoke(this, true)
        })
        drain(diagnostics)
    }
    private fun tick() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }
    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        root = temp.newFolder("private")
        db = openDb()
        files = PrivateTrackFiles(root, syncDirectory = {})
        val oldSource = checkNotNull(javaClass.classLoader?.getResourceAsStream("single_point.gpx")).use { it.readBytes() }
        library().importGpx("00000000-0000-0000-0000-000000000089", { oldSource.inputStream() }, "protected-old.gpx", CoordinateSystem.WGS84)
        oldActivity = library().history().single()
        oldBytes = checkNotNull(files.storedFile(oldActivity.asset)).readBytes()
        oldSummaryRow = db.imports().summary(oldActivity.activity.summaryId)
        sessions = ActiveSessionRepository(db, root, syncDirectory = {})
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        field("database").set(service, db)
        field("sessions").set(service, sessions)
        field("finalizer").set(service, RecordedSessionFinalizer(db, root, syncDirectory = {}))
        field("locationManager").set(service, manager)
        writer = field("writer").get(service) as ExecutorService
        diagnosticDispatcher = SamplingDiagnosticDispatcher()
        field("samplingDiagnosticDispatcher").set(service, diagnosticDispatcher)
    }

    @After fun cleanup() {
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        diagnosticDispatcher.close()
        assertTrue(diagnosticDispatcher.executor.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        db.close()
    }

    private fun assertOldData(newActivity: Boolean) {
        val history = library().history()
        assertEquals(if (newActivity) 2 else 1, history.size)
        assertEquals(oldActivity, history.single { it.activity.id == oldActivity.activity.id })
        assertEquals(oldActivity.activity, db.imports().activity(oldActivity.activity.id))
        assertEquals(oldActivity.asset, db.imports().asset(oldActivity.asset.id))
        assertEquals(oldSummaryRow, db.imports().summary(oldActivity.activity.summaryId))
        assertArrayEquals(oldBytes, checkNotNull(files.storedFile(oldActivity.asset)).readBytes())
        assertTrue(db.imports().pendingImports().isEmpty())
    }

    private fun manager() = app.getSystemService(LocationManager::class.java)
    private fun disableProvider() {
        val old = listener()
        shadowOf(manager()).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        old.onProviderDisabled(LocationManager.GPS_PROVIDER)
        drain()
        assertEquals(RecordingStatus.GPS_PROVIDER_UNAVAILABLE, state().status)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
    }
    private fun enableProviderWithoutResume() {
        shadowOf(manager()).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        command { RecordingServiceController.refresh(app, id) }
        assertEquals(RecordingStatus.PAUSED, state().status)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
        command { RecordingServiceController.refresh(app, id) }
        assertEquals(RecordingStatus.PAUSED, state().status)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
    }
    private fun queue(action: () -> Unit) {
        action()
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
    }

    @Test fun denseRejectedQualityDoesNotRotateAwayAcceptedShortDiagnosticPoints() {
        val qualityFile = File(temp.root,"selected-quality.jsonl")
        val samplingFile = File(temp.root,"selected-sampling.jsonl")
        val samplingLog = SamplingDiagnosticLog(samplingFile,0)
        field("samplingDiagnostics").set(service,samplingLog)
        field("qualityDiagnostics").set(service,LocationQualityDiagnosticLog(qualityFile,0,samplingLog.instanceToken))
        command { RecordingServiceController.start(app,id) }
        val acceptedObservations = mutableListOf<Long>()
        repeat(900) { index ->
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            val observed = SystemClock.elapsedRealtimeNanos()
            val accepted = index % 50 == 0
            listener().onLocationChanged(Location("gps").apply {
                latitude = 30.0; longitude = 120.0
                accuracy = if (accepted) 8f else 80f
                time = 1_790_000_000_000L + index * 200
                elapsedRealtimeNanos = observed
            })
            drain()
            if (accepted) acceptedObservations += observed
        }
        val rows = qualityFile.readLines().map(::JSONObject)
        assertEquals(54,rows.size)
        assertEquals(18L,row().durablePointCount)
        assertEquals(acceptedObservations,rows.filter { it.getDouble("horizontalAccuracyM") == 8.0 }
            .map { it.getLong("observationElapsedNanos") })
        assertEquals(36,rows.count { it.getDouble("horizontalAccuracyM") == 80.0 })
        val samplingRows = samplingFile.readLines().map(::JSONObject)
        assertEquals(54,samplingRows.count { it.getString("event") == "CALLBACK_RECEIVED" })
        assertEquals(18,samplingRows.count { it.getString("event") == "CHECKPOINT_ACCEPTED" })
        assertEquals(36,samplingRows.count { it.getString("event") == "CALLBACK_REJECTED" })
        for (qualityRow in rows) {
            val matching = samplingRows.filter { it.getLong("relativeMs") == qualityRow.getLong("callbackRelativeMs") &&
                it.getLong("registration") == qualityRow.getLong("registration") }
            assertEquals(1,matching.count { it.getString("event") == "CALLBACK_RECEIVED" })
            assertEquals(1,matching.count { it.getString("event") in setOf("CHECKPOINT_ACCEPTED","CALLBACK_REJECTED") })
        }
        assertFalse(File(qualityFile.parentFile,"${qualityFile.name}.previous").exists())
        assertFalse(File(samplingFile.parentFile,"${samplingFile.name}.previous").exists())
        assertTrue(qualityFile.length() <= 64 * 1024)
        command { RecordingServiceController.pause(app,id) }
        assertEquals("paused",row().state)
        assertOldData(false)
    }

    @Test fun queuedQualityKeepsReceiptSnapshotAndAcceptedDecisionIgnoresRejectedThrottle() {
        val qualityFile = File(temp.root,"queued-quality.jsonl")
        field("qualityDiagnostics").set(service,LocationQualityDiagnosticLog(qualityFile,0,"b".repeat(32)))
        command { RecordingServiceController.start(app,id) }
        emit(1,reportedAccuracy=80f)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        writer.execute { entered.countDown(); check(release.await(20,TimeUnit.SECONDS)) }
        assertTrue(entered.await(20,TimeUnit.SECONDS))
        var observed = 0L
        try {
            tick()
            observed = SystemClock.elapsedRealtimeNanos()
            val location = Location("gps").apply {
                latitude=30.0; longitude=120.0; accuracy=8f; speed=1.5f
                time=1_790_000_002_000L; elapsedRealtimeNanos=observed
            }
            listener().onLocationChanged(location)
            location.accuracy=100f; location.speed=90f
            tick(); tick()
        } finally { release.countDown() }
        drain()
        val rows = qualityFile.readLines().map(::JSONObject)
        assertEquals(2,rows.size)
        assertEquals(1L,row().durablePointCount)
        assertEquals(observed,rows.last().getLong("observationElapsedNanos"))
        assertEquals(0,rows.last().getLong("observationAgeMs"))
        assertEquals(8.0,rows.last().getDouble("horizontalAccuracyM"),0.0)
        assertEquals(1.5,rows.last().getDouble("speedMps"),0.0)
        assertOldData(false)
    }

    @Test fun unavailableQualityStorageCannotChangeDurableAcceptanceOrResume() {
        val blocked = temp.newFile("blocked-quality")
        field("qualityDiagnostics").set(service,LocationQualityDiagnosticLog(File(blocked,"quality"),0,"c".repeat(32)))
        command { RecordingServiceController.start(app,id) }
        emit(1)
        val firstBytes = journal()
        command { RecordingServiceController.pause(app,id) }
        command { RecordingServiceController.resume(app,id) }
        emit(2)
        assertEquals(2L,row().durablePointCount)
        assertEquals(1,row().currentSegmentNo)
        assertTrue(journal().size > firstBytes.size)
        assertOldData(false)
    }

    @Test fun saturatedQualityDispatcherLosesEvidenceWithoutBlockingCheckpoint() {
        val qualityFile = File(temp.root,"overflow-quality.jsonl")
        field("qualityDiagnostics").set(service,LocationQualityDiagnosticLog(qualityFile,0,"d".repeat(32)))
        command { RecordingServiceController.start(app,id) }
        diagnosticDispatcher.close()
        assertTrue(diagnosticDispatcher.executor.awaitTermination(20,TimeUnit.SECONDS))
        diagnosticDispatcher = SamplingDiagnosticDispatcher(capacity=1)
        field("samplingDiagnosticDispatcher").set(service,diagnosticDispatcher)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        diagnosticDispatcher.executor.execute { entered.countDown(); check(release.await(20,TimeUnit.SECONDS)) }
        assertTrue(entered.await(20,TimeUnit.SECONDS))
        diagnosticDispatcher.executor.execute {}
        try {
            emit(1,diagnostics=false)
            assertEquals(1L,row().durablePointCount)
            assertTrue(diagnosticDispatcher.stats().dropped > 0)
            assertFalse(qualityFile.exists())
        } finally { release.countDown() }
        // A barrier submitted to a deliberately full one-slot executor is itself rejectable.
        diagnosticDispatcher.close()
        assertTrue(diagnosticDispatcher.executor.awaitTermination(20,TimeUnit.SECONDS))
        diagnosticDispatcher = SamplingDiagnosticDispatcher()
        field("samplingDiagnosticDispatcher").set(service,diagnosticDispatcher)
        emit(2)
        assertEquals(2L,row().durablePointCount)
        assertEquals(1,qualityFile.readLines().size)
        command { RecordingServiceController.pause(app,id) }
        assertOldData(false)
    }

    @Test fun diagnosticEvidenceSeparatesQualityRejectionMockReceiptAndConfirmedCheckpoint() {
        val logFile = File(temp.root, "sampling.jsonl")
        field("samplingDiagnostics").set(service, SamplingDiagnosticLog(logFile, SystemClock.elapsedRealtimeNanos()))
        command { RecordingServiceController.start(app, id) }
        emit(1, reportedAccuracy = 80f)
        emit(2, mock = true)
        emit(3, future = true)
        emit(4)
        assertEquals(1L, row().durablePointCount)
        val lines = logFile.readLines()
        assertEquals(4, lines.count { it.contains("CALLBACK_RECEIVED") })
        assertEquals(3, lines.count { it.contains("CALLBACK_REJECTED") })
        assertEquals(1, lines.count { it.contains("CHECKPOINT_ACCEPTED") })
        for (reason in listOf("horizontal_accuracy", "mock_location", "location_observation_time")) {
            assertTrue(lines.any { it.contains("\"reason\":\"$reason\"") })
        }
        assertTrue(lines.last().contains("\"durablePoints\":1"))
        assertFalse(logFile.readText().contains(id))
        assertFalse(logFile.readText().contains("latitude"))
        assertOldData(false)
    }

    @Test fun brokenDiagnosticStorageCannotPreventAcceptPauseOrResume() {
        val blocked = temp.newFile("blocked-diagnostics")
        field("samplingDiagnostics").set(service, SamplingDiagnosticLog(File(blocked, "log"), 0))
        command { RecordingServiceController.start(app, id) }
        emit(1)
        command { RecordingServiceController.pause(app, id) }
        assertEquals("paused", row().state)
        command { RecordingServiceController.resume(app, id) }
        emit(2)
        assertEquals(2L, row().durablePointCount)
        assertEquals(1, row().currentSegmentNo)
        assertEquals("recording", row().state)
        assertOldData(false)
    }

    @Test fun oldListenerCallbackIsDiagnosedWithoutAddingAPointAfterPause() {
        val logFile = File(temp.root, "stale.jsonl")
        field("samplingDiagnostics").set(service, SamplingDiagnosticLog(logFile, SystemClock.elapsedRealtimeNanos()))
        command { RecordingServiceController.start(app, id) }
        emit(1)
        val oldListener = listener()
        command { RecordingServiceController.pause(app, id) }
        val frozen = journal()
        oldListener.onLocationChanged(Location("gps").apply {
            latitude = 30.0; longitude = 120.0; accuracy = 8f
            time = 1_790_000_009_000L; elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        drain()
        assertArrayEquals(frozen, journal())
        assertEquals(1L, row().durablePointCount)
        assertTrue(logFile.readLines().any { it.contains("CALLBACK_IGNORED") && it.contains("stale_registration") })
        assertTrue(logFile.readLines().any { it.contains("LISTENER_REMOVED") })
        assertOldData(false)
    }

    @Test fun blockedAndSaturatedDiagnosticWriterCannotBlockCheckpointsOrPauseResume() {
        diagnosticDispatcher.close()
        assertTrue(diagnosticDispatcher.executor.awaitTermination(5, TimeUnit.SECONDS))
        diagnosticDispatcher = SamplingDiagnosticDispatcher(1)
        field("samplingDiagnosticDispatcher").set(service, diagnosticDispatcher)
        field("samplingDiagnostics").set(service, SamplingDiagnosticLog(File(temp.root, "blocked-worker.jsonl"), 0))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            assertTrue(diagnosticDispatcher.offer { entered.countDown(); release.await(); true })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            queue { RecordingServiceController.start(app, id) }
            drain(diagnostics = false)
            emit(1, diagnostics = false)
            assertEquals(1L, row().durablePointCount)
            queue { RecordingServiceController.pause(app, id) }
            drain(diagnostics = false)
            assertEquals("paused", row().state)
            queue { RecordingServiceController.resume(app, id) }
            drain(diagnostics = false)
            emit(2, diagnostics = false)
            assertEquals(2L, row().durablePointCount)
            assertEquals(1, row().currentSegmentNo)
            assertEquals("recording", row().state)
            assertTrue(diagnosticDispatcher.stats().dropped > 0)
            assertEquals(1, diagnosticDispatcher.stats().queued)
            assertOldData(false)
        } finally { release.countDown() }
    }

    @Test fun disabledBeforeFirstFixWaitsAgainOnlyAfterExplicitResumeAndRefreshPreservesWait() {
        command { RecordingServiceController.start(app, id) }
        disableProvider()
        assertNull(db.sessions().session(id))
        enableProviderWithoutResume()
        command { RecordingServiceController.resume(app, id) }
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertNotNull(field("locationListener").get(service))
        assertNull(db.sessions().session(id))
        val current = listener()
        command { RecordingServiceController.refresh(app, id) }
        assertSame(current, listener())
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        emit(1)
        assertEquals(1L, row().durablePointCount)
        assertOldData(false)
    }

    @Test fun persistedProviderResumeCreatesOneSegmentAndRepeatedResumeLeavesJournalAndRegistrationUntouched() {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        val original = row()
        val bytes = journal()
        disableProvider()
        assertEquals(original, row())
        assertArrayEquals(bytes, journal())
        enableProviderWithoutResume()
        assertEquals(original, row())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        writer.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            queue { RecordingServiceController.resume(app, id) }
            queue { RecordingServiceController.resume(app, id) }
        } finally { release.countDown() }
        drain()
        val resumed = row()
        assertEquals(original.currentSegmentNo + 1, resumed.currentSegmentNo)
        assertEquals(original.durablePointCount, resumed.durablePointCount)
        assertArrayEquals(bytes, journal())
        val current = listener()
        command { RecordingServiceController.resume(app, id) }
        assertEquals(resumed, row())
        assertSame(current, listener())
        assertArrayEquals(bytes, journal())
        emit(3)
        assertEquals(2L, row().durablePointCount)
        assertEquals(resumed.currentSegmentNo, row().currentSegmentNo)
        assertOldData(false)
        command { RecordingServiceController.finish(app, id) }
        assertEquals(RecordingStatus.COMPLETED, state().status)
        val saved = library().history().single { it.activity.id == id }
        val gpx = checkNotNull(files.storedFile(saved.asset)).readBytes()
        val parsed = GpxImporter().parse(gpx.inputStream(), CoordinateSystem.WGS84).track
        assertEquals(listOf(1, 1), parsed.segments.map { it.points.size })
        assertEquals(listOf(Wgs84Coordinate(30.0, 120.001), Wgs84Coordinate(30.0, 120.003)),
            parsed.segments.flatMap { it.points }.map { it.coordinate })
        assertEquals(0.0, saved.summary.metrics.getValue("distance").value!!, 0.000001)
        val completed = row()
        val completedJournal = journal()
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        db.close()
        db = openDb()
        assertEquals(completed, row())
        assertNull(db.sessions().active())
        assertEquals(saved, library().history().single { it.activity.id == id })
        assertArrayEquals(gpx, checkNotNull(files.storedFile(saved.asset)).readBytes())
        assertArrayEquals(completedJournal, journal())
        assertOldData(true)
    }

    @Test fun repeatedExplicitResumeBeforeRegistrationCompletesDoesNotLoseFirstFixOrInventRecovery() {
        command { RecordingServiceController.start(app, id) }
        disableProvider()
        enableProviderWithoutResume()
        queue { RecordingServiceController.resume(app, id) }
        queue { RecordingServiceController.resume(app, id) }
        drain()
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertNull(db.sessions().session(id))
        assertEquals(1, shadowOf(manager()).getRequestLocationUpdateListeners().size)
        emit(1)
        assertEquals(1L, row().durablePointCount)
        assertOldData(false)
    }

    @Test fun preDisableQueuedSnapshotAndRemovedCallbacksCannotPolluteExplicitResumedSegment() {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        val old = listener()
        val bytes = journal()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        writer.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            tick()
            old.onLocationChanged(Location("gps").apply {
                latitude = 31.0
                longitude = 121.0
                accuracy = 8f
                time = 1_790_000_001_000L
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            })
            shadowOf(manager()).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
            old.onProviderDisabled(LocationManager.GPS_PROVIDER)
        } finally { release.countDown() }
        drain()
        assertEquals(1L, row().durablePointCount)
        assertArrayEquals(bytes, journal())
        enableProviderWithoutResume()
        command { RecordingServiceController.resume(app, id) }
        val resumed = row()
        val current = listener()
        old.onProviderDisabled(LocationManager.GPS_PROVIDER) // Defensive direct replay; platform removal guarantees are separate.
        old.onLocationChanged(Location("gps").apply {
            latitude = 31.0; longitude = 121.0; accuracy = 8f
            time = 1_790_000_002_000L; elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        drain()
        assertEquals(resumed, row())
        assertSame(current, listener())
        assertArrayEquals(bytes, journal())
        emit(3)
        assertEquals(2L, row().durablePointCount)
        assertOldData(false)
    }

    @Test fun queuedResumePreflightFailurePreservesCheckpointAndStopsOldListenerBeforeLaterExplicitResume() {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        val before = row()
        val bytes = journal()
        assertTrue(RecordingServiceController.resume(app, id) is RecordingRequestResult.Queued)
        shadowOf(manager()).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
        assertEquals(before.durablePointCount, state().durablePointCount)
        drain()
        assertEquals(RecordingStatus.GPS_PROVIDER_UNAVAILABLE, state().status)
        assertEquals(before.durablePointCount, state().durablePointCount)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
        enableProviderWithoutResume()
        command { RecordingServiceController.resume(app, id) }
        assertEquals(before.currentSegmentNo + 1, row().currentSegmentNo)
        emit(3)
        assertEquals(2L, row().durablePointCount)
        assertOldData(false)
    }

    @Test fun providerReenabledBeforeDisabledWriterRunsPublishesPausedWithoutRestartingListener() {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        val before = row()
        val bytes = journal()
        val old = listener()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        writer.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            shadowOf(manager()).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
            old.onProviderDisabled(LocationManager.GPS_PROVIDER)
            shadowOf(manager()).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        } finally { release.countDown() }
        drain()
        assertEquals(RecordingStatus.PAUSED, state().status)
        assertNull(state().reasonCode)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        assertOldData(false)
    }

    @Test fun permissionRevocationWinsOverProviderDisabledAndPreservesConfirmedRecord() {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        val before = row()
        val bytes = journal()
        val old = listener()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(manager()).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        old.onProviderDisabled(LocationManager.GPS_PROVIDER)
        drain()
        assertEquals(RecordingStatus.PERMISSION_REQUIRED, state().status)
        assertEquals("LOCATION_ACCESS_REVOKED", state().reasonCode)
        assertEquals(before.durablePointCount, state().durablePointCount)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
        assertOldData(false)
    }

    @Test fun initialUnownedStartPreflightFailureReturnsIdleAfterProviderRestoresAndNewStartWorks() {
        assertTrue(RecordingServiceController.start(app, id) is RecordingRequestResult.Queued)
        shadowOf(manager()).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
        drain()
        assertEquals(RecordingStatus.GPS_PROVIDER_UNAVAILABLE, state().status)
        assertNull(field("currentSessionId").get(service))
        assertNull(db.sessions().session(id))
        assertNull(field("locationListener").get(service))
        shadowOf(manager()).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        command { RecordingServiceController.refresh(app, id) }
        assertEquals(RecordingStatus.IDLE, state().status)
        assertNull(field("currentSessionId").get(service))
        assertNull(db.sessions().session(id))
        command { RecordingServiceController.start(app, id) }
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        emit(1)
        assertEquals(1L, row().durablePointCount)
        assertOldData(false)
    }
}
