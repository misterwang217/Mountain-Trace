package com.example.shanji.dev.recording

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.content.pm.PackageManager
import android.provider.Settings
import android.os.Looper
import android.os.SystemClock
import java.time.Duration
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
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

/** Actual service, confirmed snapshot, projection, finalizer, GPX and reopened database; synthetic GPS only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingQualityGapPipelineTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var service: RecordingLocationService
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var sessions: ActiveSessionRepository
    private lateinit var writer: ExecutorService
    private val id = "00000000-0000-0000-0000-000000000086"
    private var commandId = 0
    private lateinit var files: PrivateTrackFiles
    private lateinit var oldActivity: SavedActivity
    private lateinit var oldBytes: ByteArray
    private lateinit var oldSummaryRow: SummaryRow
    private val databaseFile get() = File(temp.root, "gap.db")
    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()
    private fun library() = GpxRepository(db, files)
    private fun field(name: String) = RecordingLocationService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun listener() = field("locationListener").get(service) as LocationListener
    private fun state() = field("currentState").get(service) as RecordingServiceState
    private fun row() = checkNotNull(db.sessions().session(id))
    private fun journal() = File(root, row().journalRelativePath).readBytes()
    private fun drain() {
        repeat(2) {
            writer.submit {}.get(20, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private fun command(action: () -> Unit) {
        action()
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
        drain()
    }
    private fun emit(number: Int, reportedAccuracy: Float? = 8f, mock: Boolean = false, future: Boolean = false) {
        tick()
        listener().onLocationChanged(Location("gps").apply {
            latitude = if (number == 2) 30.02 else 30.0
            longitude = 120.0 + number / 1000.0
            if (reportedAccuracy != null) accuracy = reportedAccuracy
            time = 1_790_000_000_000L + number * 1000
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() + if (future) 1_000_000_000L else 0L
            if (mock) javaClass.getDeclaredMethod("setIsFromMockProvider", Boolean::class.javaPrimitiveType).invoke(this, true)
        })
        drain()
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
        library().importGpx("00000000-0000-0000-0000-000000000087", { oldSource.inputStream() }, "protected-old.gpx", CoordinateSystem.WGS84)
        oldActivity = library().history().single()
        oldBytes = checkNotNull(files.storedFile(oldActivity.asset)).readBytes()
        oldSummaryRow = db.imports().summary(oldActivity.activity.summaryId)
        sessions = ActiveSessionRepository(db, root, syncDirectory = {})
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        // manifest=NONE omits AndroidX's merged permission for package-private receivers.
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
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
    }

    @After fun cleanup() {
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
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

    private fun checkProjectionAndFinish(split: Boolean,
        finish: () -> Unit = { command { RecordingServiceController.finish(app, id) } }) {
        val current = row()
        assertEquals(2L, current.durablePointCount)
        val snapshot = (sessions.readConfirmedProgressSnapshot(id, current.durableSequence,
            current.durablePointCount) as ConfirmedProgressSnapshotResult.Available).snapshot
        assertEquals(listOf(1L, 2L), snapshot.samples.map { it.sequence })
        assertEquals(if (split) listOf(0, 1) else listOf(0, 0), snapshot.samples.map { it.segmentIndex })
        val coordinates = listOf(Wgs84Coordinate(30.0, 120.001), Wgs84Coordinate(30.0, 120.003))
        assertEquals(coordinates, snapshot.samples.map { Wgs84Coordinate(it.latitudeDeg, it.longitudeDeg) })
        val projection = RecordedTrackProjector.project(snapshot.samples)
        assertEquals(2, projection.sourcePointCount)
        assertEquals(if (split) 2 else 1, projection.segmentCount)
        assertEquals(if (split) listOf(listOf(coordinates[0]), listOf(coordinates[1])) else listOf(coordinates),
            checkNotNull(projection.displayTrack).segments)
        assertEquals(if (split) listOf(1, 1) else listOf(2), projection.outline.segments.map { it.points.size })
        val expectedDistance = if (split) 0.0 else TrackAnalyzer.distanceM(coordinates[0], coordinates[1])
        assertEquals(expectedDistance, projection.distance.value!!, 0.000001)
        assertEquals(2.0, projection.totalTime.value!!, 0.000001) // UTC elapsed includes the explicit pause gap.
        assertOldData(false)
        val originalJournal = journal()
        finish()
        assertEquals(RecordingStatus.COMPLETED, state().status)
        assertNull(db.sessions().active())
        val completed = row()
        val saved = library().history().single { it.activity.id == id }
        val gpx = checkNotNull(files.storedFile(saved.asset)).readBytes()
        val parsed = GpxImporter().parse(gpx.inputStream(), CoordinateSystem.WGS84).track
        assertEquals(2, parsed.pointCount)
        assertEquals(if (split) listOf(1, 1) else listOf(2), parsed.segments.map { it.points.size })
        assertEquals(coordinates, parsed.segments.flatMap { it.points }.map { it.coordinate })
        assertEquals(projection.displayTrack, MapDisplayTrackBuilder.build(parsed))
        assertEquals(expectedDistance, TrackAnalyzer().analyze(parsed).metrics.getValue("distance").value!!, 0.000001)
        assertEquals(2.0, TrackAnalyzer().analyze(parsed).metrics.getValue("total_time").value!!, 0.000001)
        assertEquals(sha256(gpx), saved.asset.sha256)
        assertEquals(saved.asset.sha256, saved.summary.inputSha256)
        assertEquals(expectedDistance, saved.summary.metrics.getValue("distance").value!!, 0.000001)
        assertEquals(2.0, saved.summary.metrics.getValue("total_time").value!!, 0.000001)
        assertArrayEquals(originalJournal, journal())
        assertOldData(true)
        // Drain and destroy the actual service before reopening the file-backed database.
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        db.close()
        db = openDb()
        assertEquals(completed, row())
        assertEquals(saved, library().history().single { it.activity.id == id })
        assertArrayEquals(originalJournal, journal())
        assertArrayEquals(gpx, checkNotNull(files.storedFile(saved.asset)).readBytes())
        assertOldData(true)
    }

    @Test fun actualServiceRecoverySnapshotsCanFeedIndependentReadbackTools() {
        val destination = System.getenv("SHANJI_RECOVERY_FIXTURE292")?.let { File(it) }
            ?: File(temp.root, "readback-fixture")
        check(!destination.exists())
        check(destination.mkdirs())
        fun capture(name: String) {
            if (!writer.isShutdown) drain() else assertTrue(writer.isTerminated)
            val stage = File(destination, name)
            check(stage.mkdirs())
            val databaseFolder = File(stage, "databases").apply { check(mkdirs()) }
            // Only synthetic test data: no device database is checkpointed or copied.
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use {
                check(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
            databaseFile.copyTo(File(databaseFolder, "shanji.db"))
            val wal = File(databaseFile.path + "-wal")
            if (wal.exists()) wal.copyTo(File(databaseFolder, "shanji.db-wal"))
            check(root.copyRecursively(File(stage, "files")))
            val capturedState = field("currentState").get(service) as RecordingServiceState?
            File(stage, "status.txt").writeText(capturedState?.status?.name ?: "UNINITIALIZED")
        }
        capture("baseline")
        command { RecordingServiceController.start(app, id) }
        emit(1)
        emit(3)
        capture("anchor")
        val before = row()
        val bytes = journal()
        reopenWithFreshService()
        val receipt = inspectedReceipt()
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        capture("reopened")
        checkProjectionAndFinish(split = false) {
            command { assertTrue(RecordingServiceController.finishRecovered(app, receipt) is RecoveryCommandRequest.Queued) }
        }
        capture("saved")
        assertOldData(true)
    }

    private fun rejectedGap(vararg badReceipts: Pair<String, () -> Unit>) {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        val before = row()
        val bytes = journal()
        badReceipts.forEach { (reason, bad) ->
            bad()
            assertEquals(reason, state().reasonCode)
            assertEquals(before, row())
            assertArrayEquals(bytes, journal())
            assertOldData(false)
        }
        emit(3)
        checkProjectionAndFinish(split = false)
    }

    @Test fun consecutiveQualityRejectionsConnectOnlyAcceptedCoordinatesAcrossPreviewGpxAndReopen() =
        rejectedGap("horizontal_accuracy" to { emit(2, reportedAccuracy = 251.63f) },
            "horizontal_accuracy_missing" to { emit(2, reportedAccuracy = null) })

    @Test fun mockAndFutureRejectionsConnectOnlyAcceptedCoordinatesAcrossPreviewGpxAndReopen() =
        rejectedGap("mock_location" to { emit(2, mock = true) },
            "location_observation_time" to { emit(2, future = true) })

    @Test fun explicitPauseResumeSeparatesAcceptedCoordinatesAndDoesNotCountCrossGapDistance() {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        command { RecordingServiceController.pause(app, id) }
        command { RecordingServiceController.resume(app, id) }
        emit(3)
        checkProjectionAndFinish(split = true)
    }

    @Test fun offlineGpsPauseResumeFinishesAndReopensWithoutNetworkPermissionsOrProvider() {
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        shadowOf(connectivity).setActiveNetworkInfo(null)
        shadowOf(app).denyPermissions(Manifest.permission.INTERNET, Manifest.permission.ACCESS_NETWORK_STATE)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
        // API 28's shadow reads provider availability from this system setting.
        Settings.Secure.putString(app.contentResolver, Settings.Secure.LOCATION_PROVIDERS_ALLOWED,
            LocationManager.GPS_PROVIDER)
        assertNull(connectivity.activeNetworkInfo)
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.INTERNET))
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE))
        assertTrue(manager.isProviderEnabled(LocationManager.GPS_PROVIDER))
        assertFalse(manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))

        command { RecordingServiceController.start(app, id) }
        emit(1)
        assertEquals(1L, row().durablePointCount)
        val oldListener = listener()
        command { RecordingServiceController.pause(app, id) }
        val pausedRow = row()
        val pausedJournal = journal()
        tick()
        oldListener.onLocationChanged(Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 30.02; longitude = 120.002; accuracy = 8f
            time = 1_790_000_002_000L
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        drain()
        assertEquals(pausedRow, row())
        assertArrayEquals(pausedJournal, journal())
        command { RecordingServiceController.resume(app, id) }
        emit(3)
        // Existing integration assertions cover confirmed preview, two GPX segments,
        // original WGS84 points/statistics, reopened database and protected old activity.
        checkProjectionAndFinish(split = true)
        assertNull(connectivity.activeNetworkInfo)
        assertFalse(manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
    }

    private fun queuedFixThenFinish(): LocationListener {
        val old = listener()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        writer.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            lateFix(old)
            RecordingServiceController.finish(app, id)
            service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
            assertEquals(RecordingStatus.STOPPING, state().status)
            assertFalse(field("acceptingLocations").getBoolean(service))
            assertNull(field("locationListener").get(service))
        } finally { release.countDown() }
        drain()
        return old
    }

    private fun lateFix(target: LocationListener) {
        tick()
        target.onLocationChanged(Location("gps").apply {
            latitude = 31.0
            longitude = 121.0
            accuracy = 5f
            time = 1_790_000_010_000L
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
    }

    @Test fun finishExcludesQueuedAndLateFixesFromGpxSummaryAndReopenedDatabase() {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        emit(3)
        checkProjectionAndFinish(split = false, finish = {
            val old = queuedFixThenFinish()
            assertEquals(RecordingStatus.COMPLETED, state().status)
            val completed = row()
            val bytes = journal()
            val completedState = state()
            lateFix(old)
            old.onProviderDisabled(LocationManager.GPS_PROVIDER)
            drain()
            assertEquals(completedState, state())
            assertEquals(completed, row())
            assertArrayEquals(bytes, journal())
            assertNull(field("locationListener").get(service))
            assertFalse(field("acceptingLocations").getBoolean(service))
        })
    }

    @Test fun finishBeforeFirstCheckpointDropsQueuedFixAndKeepsOldActivityAcrossReopen() {
        command { RecordingServiceController.start(app, id) }
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        val old = queuedFixThenFinish()
        assertEquals(RecordingStatus.EMPTY_STOPPED, state().status)
        val stopped = state()
        lateFix(old)
        old.onProviderDisabled(LocationManager.GPS_PROVIDER)
        drain()
        assertEquals(stopped, state())
        assertNull(db.sessions().session(id))
        assertNull(db.sessions().active())
        assertNull(field("locationListener").get(service))
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertOldData(false)
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        db.close()
        db = openDb()
        assertNull(db.sessions().session(id))
        assertNull(db.sessions().active())
        assertOldData(false)
    }

    /** Orderly adapter destruction + real file database reopen, not an OS process kill. */
    private fun reopenWithFreshService() {
        val before = row()
        val bytes = journal()
        val oldService = service
        val oldWriter = writer
        service.onDestroy()
        assertTrue(oldWriter.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(field("locationListener").get(oldService))
        db.close()
        db = openDb()
        sessions = ActiveSessionRepository(db, root, syncDirectory = {})
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        field("database").set(service, db)
        field("sessions").set(service, sessions)
        field("finalizer").set(service, RecordedSessionFinalizer(db, root, syncDirectory = {}))
        field("locationManager").set(service, app.getSystemService(LocationManager::class.java))
        writer = field("writer").get(service) as ExecutorService
        assertNotSame(oldService, service)
        assertNotSame(oldWriter, writer)
        command { RecordingServiceController.refresh(app, id) }
        assertEquals(RecordingStatus.RECOVERY_REQUIRED, state().status)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        assertNull(field("locationListener").get(service))
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(state().samplingStartedElapsedRealtimeNanos)
        assertNull(state().lastAcceptedElapsedRealtimeNanos)
        assertOldData(false)
    }

    private fun inspectedReceipt(): RecoveryInspection {
        val receipts = mutableListOf<RecoveryInspection>()
        val before = row()
        val bytes = journal()
        RecordingServiceController.observeRecoveryInspection(app) { _, inspection -> receipts.add(inspection) }.use {
            command { assertTrue(RecordingServiceController.inspectRecovery(app, id) is RecoveryCommandRequest.Queued) }
        }
        val receipt = receipts.single()
        assertEquals(id, receipt.sessionId)
        assertEquals(RecoveryInspectionStatus.READY, receipt.status)
        assertTrue(RecoveryAction.RESUME in receipt.allowedActions)
        assertTrue(RecoveryAction.FINISH in receipt.allowedActions)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        return receipt
    }

    private fun coldResume(paused: Boolean) {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        if (paused) command { RecordingServiceController.pause(app, id) }
        reopenWithFreshService()
        val receipt = inspectedReceipt()
        val originalJournal = journal()
        command { assertTrue(RecordingServiceController.resumeRecovered(app, receipt) is RecoveryCommandRequest.Queued) }
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertEquals(1L, row().durablePointCount)
        assertEquals(1, row().currentSegmentNo)
        assertArrayEquals(originalJournal, journal())
        assertNotNull(state().samplingStartedElapsedRealtimeNanos)
        assertNull(state().lastAcceptedElapsedRealtimeNanos)
        emit(3)
        assertNotNull(state().lastAcceptedElapsedRealtimeNanos)
        checkProjectionAndFinish(split = true)
    }

    @Test fun recordingColdRestartRequiresInspectionThenExplicitResumeAndPreservesSegmentBoundary() = coldResume(false)

    @Test fun pausedColdRestartRequiresInspectionThenExplicitResumeAndPreservesSegmentBoundary() = coldResume(true)

    @Test fun staleColdResumeReceiptRejectsOnServiceWriterThenFreshInspectionCanResume() {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        reopenWithFreshService()
        val staleReceipt = inspectedReceipt()
        // A real persisted recovery transition invalidates an earlier, otherwise valid receipt.
        assertEquals(SessionRecoveryStatus.READY, sessions.recover(id).status)
        val before = row()
        val bytes = journal()
        assertTrue(before.revision > checkNotNull(staleReceipt.inspectedRevision))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val rejected = mutableListOf<RecoveryInspection>()
        val blocker = writer.submit {
            entered.countDown()
            check(release.await(20, TimeUnit.SECONDS))
        }
        RecordingServiceController.observeRecoveryInspection(app) { _, inspection -> rejected.add(inspection) }.use {
            try {
                assertTrue(entered.await(20, TimeUnit.SECONDS))
                assertTrue(RecordingServiceController.resumeRecovered(app, staleReceipt) is RecoveryCommandRequest.Queued)
                service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
                assertEquals(RecordingStatus.STARTING, state().status)
                assertEquals("RECOVERY_ACTION_PENDING", state().reasonCode)
                assertTrue(field("foregroundStarted").getBoolean(service))
                assertNull(field("locationListener").get(service))
                assertFalse(field("acceptingLocations").getBoolean(service))
            } finally {
                release.countDown()
            }
            blocker.get(20, TimeUnit.SECONDS)
            drain()
        }
        assertEquals(RecoveryInspectionStatus.CHANGED, rejected.single().status)
        assertEquals("INSPECTION_RECEIPT_CHANGED", rejected.single().reasonCode)
        assertTrue(rejected.single().allowedActions.isEmpty())
        assertEquals(RecordingStatus.RECOVERY_REQUIRED, state().status)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        assertNull(field("locationListener").get(service))
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertOldData(false)
        // The rejected command stops its service; a real subsequent open creates a new instance.
        assertTrue(shadowOf(service).isStoppedBySelf)
        reopenWithFreshService()
        val freshReceipt = inspectedReceipt()
        assertEquals(before.revision, freshReceipt.inspectedRevision)
        command { assertTrue(RecordingServiceController.resumeRecovered(app, freshReceipt) is RecoveryCommandRequest.Queued) }
        assertEquals(id, state().sessionId)
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertEquals(before.currentSegmentNo + 1, row().currentSegmentNo)
        assertEquals(before.durableSequence, row().durableSequence)
        assertEquals(before.durablePointCount, row().durablePointCount)
        assertArrayEquals(bytes, journal())
        assertNotNull(field("locationListener").get(service))
        assertTrue(field("acceptingLocations").getBoolean(service))
        assertOldData(false)
    }

    @Test fun offlineColdRestartCanFinishConfirmedPrefixWithoutANewFixOrNetwork() {
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        shadowOf(connectivity).setActiveNetworkInfo(null)
        shadowOf(app).denyPermissions(Manifest.permission.INTERNET, Manifest.permission.ACCESS_NETWORK_STATE)
        val manager = app.getSystemService(LocationManager::class.java)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.LOCATION_PROVIDERS_ALLOWED,
            LocationManager.GPS_PROVIDER)
        assertNull(connectivity.activeNetworkInfo)
        assertFalse(manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.INTERNET))
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE))
        command { RecordingServiceController.start(app, id) }
        emit(1)
        emit(3)
        val confirmed = row()
        val originalJournal = journal()
        reopenWithFreshService()
        assertEquals(confirmed, row())
        assertArrayEquals(originalJournal, journal())
        val receipt = inspectedReceipt()
        // No location is emitted after reopen: finish must use the confirmed prefix alone.
        checkProjectionAndFinish(split = false) {
            command { assertTrue(RecordingServiceController.finishRecovered(app, receipt) is RecoveryCommandRequest.Queued) }
            assertNull(field("locationListener").get(service))
            assertFalse(field("acceptingLocations").getBoolean(service))
            assertNull(state().samplingStartedElapsedRealtimeNanos)
        }
        assertNull(connectivity.activeNetworkInfo)
        assertFalse(manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
    }

    @Test fun recordingColdRestartCanExplicitlyFinishConfirmedPrefixWithoutStartingGps() {
        command { RecordingServiceController.start(app, id) }
        emit(1)
        emit(3)
        reopenWithFreshService()
        val receipt = inspectedReceipt()
        checkProjectionAndFinish(split = false) {
            command { assertTrue(RecordingServiceController.finishRecovered(app, receipt) is RecoveryCommandRequest.Queued) }
            assertNull(field("locationListener").get(service))
            assertFalse(field("acceptingLocations").getBoolean(service))
        }
    }
}
