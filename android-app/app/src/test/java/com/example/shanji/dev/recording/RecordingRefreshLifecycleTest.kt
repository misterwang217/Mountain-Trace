package com.example.shanji.dev.recording

import android.Manifest
import android.app.Application
import android.location.LocationManager
import android.location.Location
import android.location.LocationListener
import android.os.Looper
import android.os.SystemClock
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.ui.recordUiStateFromService
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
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

/** Exercises the service snapshot producer, rather than injecting a recovery UI snapshot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingRefreshLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var db: ImportDatabase
    private lateinit var sessions: ActiveSessionRepository
    private lateinit var service: RecordingLocationService
    private lateinit var writer: ExecutorService
    private lateinit var root: File
    private val id = "00000000-0000-0000-0000-000000000001"
    private var commandId = 0
    private var callbackClockOriginNanos = 0L

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        root = temp.newFolder("private")
        db = Room.databaseBuilder(app, ImportDatabase::class.java, File(temp.root, "refresh.db").absolutePath)
            .allowMainThreadQueries().build()
        sessions = ActiveSessionRepository(db, root,
            Clock.fixed(Instant.parse("2026-10-03T00:00:00Z"), ZoneOffset.UTC), syncDirectory = {})
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        field("database").set(service, db)
        field("sessions").set(service, sessions)
        writer = field("writer").get(service) as ExecutorService
    }

    @After fun teardown() {
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        db.close()
    }

    private fun field(name: String) = RecordingLocationService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun state() = field("currentState").get(service) as RecordingServiceState
    // Independent asynchronous sidecar summaries are not the recorder facts checked by refresh.
    private fun stripStartupSummary(state: RecordingServiceState) = state.copy(
        startupObservationState = null,
        startupRetentionStatus = null,
        startupObservationCount = 0,
        startupAckCount = 0,
        startupReason = null,
        startupWindowSessionId = null,
        startupRegistrationEpoch = null,
        currentRegistrationEpoch = null,
        startupSegmentIndex = null,
        startupObservationGap = false,
    )
    private fun drain() {
        writer.submit {}.get(20, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        writer.submit {}.get(20, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun dispatchQueued() {
        val intent = checkNotNull(shadowOf(app).nextStartedService)
        service.onStartCommand(intent, 0, ++commandId)
        drain()
    }
    private fun reopenDatabase() {
        writer.submit {}.get(20, TimeUnit.SECONDS)
        db.close()
        db = Room.databaseBuilder(app, ImportDatabase::class.java, File(temp.root, "refresh.db").absolutePath)
            .allowMainThreadQueries().build()
        sessions = ActiveSessionRepository(db, root,
            Clock.fixed(Instant.parse("2026-10-03T00:00:00Z"), ZoneOffset.UTC), syncDirectory = {})
        field("database").set(service, db)
        field("sessions").set(service, sessions)
    }
    private fun seed(points: Int, paused: Boolean) {
        var row = sessions.beginRecording(id, sessions.start(id).revision)
        for (sequence in 1L..points.toLong()) {
            val sample = RecordedSample(id, sequence, 0, 30.0, 120.0 + sequence / 10_000.0,
                1_790_000_000_000 + sequence * 1000, sequence * 1_000_000_000,
                "gps", 5.0, 100.0, null, 1_790_000_000_050 + sequence * 1000)
            assertEquals(SampleDecisionStatus.ACCEPTED,
                sessions.appendCheckpoint(id, row.revision, sample, SampleQualityPolicy()).status)
            row = db.sessions().session(id)!!
        }
        if (paused) sessions.pause(id, row.revision)
    }
    private fun assertColdRecovery(points: Int, paused: Boolean) {
        seed(points, paused)
        val before = db.sessions().session(id)!!
        val journal = File(root, before.journalRelativePath).readBytes()
        repeat(2) {
            RecordingServiceController.refresh(app, id)
            dispatchQueued()
            assertEquals(RecordingStatus.RECOVERY_REQUIRED, state().status)
            assertEquals(id, state().sessionId)
            assertEquals(points.toLong(), state().durablePointCount)
            assertEquals(points.toLong(), state().durableSequence)
            assertEquals(before, db.sessions().session(id))
            assertArrayEquals(journal, File(root, before.journalRelativePath).readBytes())
            assertFalse(field("acceptingLocations").getBoolean(service))
            assertNull(field("locationListener").get(service))
        }
        val inspection = sessions.inspectRecovery(id, WriterQuiescenceProof(id, before.revision))
        assertEquals(if (points == 0) RecoveryInspectionStatus.ZERO_POINT else RecoveryInspectionStatus.READY, inspection.status)
    }

    @Test fun coldRecordingWithoutPermissionRemainsRecoverableAcrossRefreshes() = assertColdRecovery(27, false)
    @Test fun coldPausedWithoutPermissionRemainsRecoverableAcrossRefreshes() = assertColdRecovery(27, true)
    @Test fun coldEmptyWithoutPermissionRemainsRecoverableAcrossRefreshes() = assertColdRecovery(0, false)

    private fun startWaiting() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        assertTrue(RecordingServiceController.start(app, id) is RecordingRequestResult.Queued)
        dispatchQueued()
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        callbackClockOriginNanos = SystemClock.elapsedRealtimeNanos()
    }

    private fun emitLocation(latitude: Double = 30.0, nanos: Long = 1_000_000_000L, accuracyM: Float = 8f) {
        val capturedNanos = callbackClockOriginNanos + nanos
        val advanceNanos = capturedNanos - SystemClock.elapsedRealtimeNanos()
        if (advanceNanos > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofNanos(advanceNanos))
        val listener = field("locationListener").get(service) as LocationListener
        listener.onLocationChanged(Location("gps").apply {
            this.latitude = latitude
            longitude = 120.0
            accuracy = accuracyM
            time = 1_790_000_000_000L
            elapsedRealtimeNanos = capturedNanos
        })
        drain()
    }

    private fun reconcilePrecision(precise: Boolean) {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (precise) shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        else shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        // Deliberately stale caller flags: the service must read actual permission grants.
        assertTrue(RecordingServiceController.reconcileLocationAccess(app, !precise, false))
        dispatchQueued()
        assertEquals(if (precise) RecordingLocationPrecision.PRECISE else RecordingLocationPrecision.APPROXIMATE,
            state().locationPrecision)
    }

    @Test fun precisionChangesWhileWaitingKeepSameListenerAndDoNotCreateDurablePoints() {
        startWaiting()
        val before = state()
        val listener = field("locationListener").get(service)
        listOf(false, true, false, true).forEach { precise ->
            reconcilePrecision(precise)
            assertEquals(before.copy(locationPrecision = state().locationPrecision), state())
            assertSame(listener, field("locationListener").get(service))
            assertTrue(field("acceptingLocations").getBoolean(service))
            assertNull(db.sessions().active())
            assertTrue(db.imports().activities().isEmpty())
        }
    }

    @Test fun coarseThenPreciseRefreshRetainsAcceptedReceiptAndRejectsCoarseAccuracyWithoutRewriting() {
        startWaiting()
        emitLocation()
        val before = state()
        val row = checkNotNull(db.sessions().session(id))
        val journal = File(root, row.journalRelativePath).readBytes()
        val listener = field("locationListener").get(service)
        reconcilePrecision(false)
        assertEquals(stripStartupSummary(before.copy(locationPrecision = RecordingLocationPrecision.APPROXIMATE)),
            stripStartupSummary(state()))
        emitLocation(nanos = 2_000_000_000L, accuracyM = 250f)
        assertEquals("horizontal_accuracy", state().reasonCode)
        assertEquals(before.lastAcceptedElapsedRealtimeNanos, state().lastAcceptedElapsedRealtimeNanos)
        val rejected = state()
        reconcilePrecision(true)
        assertEquals(rejected.copy(locationPrecision = RecordingLocationPrecision.PRECISE), state())
        assertEquals(row, db.sessions().session(id))
        assertArrayEquals(journal, File(root, row.journalRelativePath).readBytes())
        assertSame(listener, field("locationListener").get(service))
        assertTrue(db.imports().activities().isEmpty())
        reopenDatabase()
        assertEquals(row, db.sessions().active())
        assertArrayEquals(journal, File(root, row.journalRelativePath).readBytes())
    }

    @Test fun regrantingPrecisionAfterRevocationDoesNotRestartUntilExplicitResume() {
        startWaiting()
        emitLocation()
        val row = checkNotNull(db.sessions().session(id))
        val journal = File(root, row.journalRelativePath).readBytes()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertTrue(RecordingServiceController.reconcileLocationAccess(app, true, true))
        dispatchQueued()
        assertEquals(RecordingStatus.PERMISSION_REQUIRED, state().status)
        listOf(false, true).forEach { precise ->
            reconcilePrecision(precise)
            assertEquals(RecordingStatus.PAUSED, state().status)
            assertEquals("LOCATION_ACCESS_REVOKED", state().reasonCode)
            assertFalse(field("acceptingLocations").getBoolean(service))
            assertNull(field("locationListener").get(service))
            assertNull(state().samplingStartedElapsedRealtimeNanos)
            assertNull(state().lastAcceptedElapsedRealtimeNanos)
            assertEquals(row, db.sessions().session(id))
            assertArrayEquals(journal, File(root, row.journalRelativePath).readBytes())
        }
        assertTrue(RecordingServiceController.resume(app, id) is RecordingRequestResult.Queued)
        dispatchQueued()
        assertTrue(field("acceptingLocations").getBoolean(service))
        assertNotNull(field("locationListener").get(service))
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertEquals(1, state().segmentIndex)
        assertEquals(1L, state().durablePointCount)
        emitLocation(nanos = 3_000_000_000L)
        assertEquals(2L, state().durablePointCount)
        assertEquals(1, state().segmentIndex)
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun waitingRefreshWithoutDurableRowKeepsSessionAndListener() {
        startWaiting()
        val listener = field("locationListener").get(service)
        repeat(2) {
            RecordingServiceController.refresh(app, id)
            dispatchQueued()
            assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
            assertEquals(id, state().sessionId)
            assertTrue(field("acceptingLocations").getBoolean(service))
            assertSame(listener, field("locationListener").get(service))
            assertNull(db.sessions().active())
        }
        reopenDatabase()
        assertNull(db.sessions().active())
    }

    @Test fun rejectedFirstReceiptSurvivesRefreshWithoutCreatingActivity() {
        startWaiting()
        emitLocation(latitude = 91.0)
        val before = state()
        assertEquals("invalid_sample", before.reasonCode)
        assertEquals(8.0, before.latestHorizontalAccuracyM!!, 0.0)
        assertNull(recordUiStateFromService(before).failure)
        assertNotNull(recordUiStateFromService(before).sampleQualityMessage)
        RecordingServiceController.refresh(app, id)
        dispatchQueued()
        assertEquals(stripStartupSummary(before), stripStartupSummary(state()))
        assertNull(db.sessions().active())
    }

    @Test fun acceptedReceiptAndRejectedReceiptSurviveLiveRefresh() {
        startWaiting()
        emitLocation()
        emitLocation(nanos = 2_000_000_000L)
        assertEquals(1000L, state().lastSampleIntervalMs)
        val accepted = state()
        RecordingServiceController.refresh(app, id)
        dispatchQueued()
        assertEquals(accepted, state())
        emitLocation(latitude = 91.0, nanos = 3_000_000_000L)
        val before = state()
        val row = db.sessions().session(id)!!
        val journal = File(root, row.journalRelativePath).readBytes()
        assertEquals("invalid_sample", before.reasonCode)
        assertNull(recordUiStateFromService(before).failure)
        assertNotNull(recordUiStateFromService(before).sampleQualityMessage)
        RecordingServiceController.refresh(app, id)
        dispatchQueued()
        assertEquals(before, state())
        assertEquals(row, db.sessions().session(id))
        assertArrayEquals(journal, File(root, row.journalRelativePath).readBytes())
        reopenDatabase()
        assertEquals(row, db.sessions().active())
        assertArrayEquals(journal, File(root, row.journalRelativePath).readBytes())
    }

    @Test fun waitingRefreshDetectsRevocationBeforeFirstDurablePoint() {
        startWaiting()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertTrue(RecordingServiceController.reconcileLocationAccess(app, false, false))
        dispatchQueued()
        assertEquals(RecordingStatus.PERMISSION_REQUIRED, state().status)
        assertEquals(id, state().sessionId)
        assertEquals("LOCATION_ACCESS_REVOKED", state().reasonCode)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
        assertNull(db.sessions().active())
        reopenDatabase()
        assertNull(db.sessions().active())
    }

    @Test fun globalAndUnrelatedRefreshCannotEraseOwnedWaitingSession() {
        startWaiting()
        emitLocation(latitude = 91.0)
        val before = state()
        listOf(null, "00000000-0000-0000-0000-000000000002").forEach { requested ->
            RecordingServiceController.refresh(app, requested)
            dispatchQueued()
            assertEquals(before, state())
            assertNull(db.sessions().active())
            assertTrue(field("acceptingLocations").getBoolean(service))
        }
    }

    @Test fun refreshBeforeMainListenerRegistrationKeepsWaitingIdentity() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        RecordingServiceController.start(app, id)
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
        writer.submit {}.get(20, TimeUnit.SECONDS)
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertNull(field("locationListener").get(service))
        RecordingServiceController.refresh(app)
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
        writer.submit {}.get(20, TimeUnit.SECONDS)
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertEquals(id, state().sessionId)
        assertNull(db.sessions().active())
        drain()
        assertNotNull(field("locationListener").get(service))
    }

    @Test fun waitingRefreshDetectsSystemLocationDisabledAndStopsListener() {
        startWaiting()
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(false)
        RecordingServiceController.refresh(app)
        dispatchQueued()
        assertEquals(RecordingStatus.LOCATION_DISABLED, state().status)
        assertEquals(id, state().sessionId)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
        RecordingServiceController.refresh(app)
        dispatchQueued()
        assertEquals(RecordingStatus.LOCATION_DISABLED, state().status)
        assertNull(db.sessions().active())
    }

    @Test fun liveResumeThenRevocationStillStopsSamplingAndRequiresPermission() {
        seed(27, true)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        assertTrue(RecordingServiceController.resume(app, id) is RecordingRequestResult.Queued)
        dispatchQueued()
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertTrue(field("acceptingLocations").getBoolean(service))
        assertNotNull(field("locationListener").get(service))
        val before = db.sessions().session(id)!!
        val journal = File(root, before.journalRelativePath).readBytes()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertTrue(RecordingServiceController.reconcileLocationAccess(app, false, false))
        dispatchQueued()
        assertEquals(RecordingStatus.PERMISSION_REQUIRED, state().status)
        assertEquals("LOCATION_ACCESS_REVOKED", state().reasonCode)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
        assertEquals(before, db.sessions().session(id))
        assertArrayEquals(journal, File(root, before.journalRelativePath).readBytes())
    }
}

