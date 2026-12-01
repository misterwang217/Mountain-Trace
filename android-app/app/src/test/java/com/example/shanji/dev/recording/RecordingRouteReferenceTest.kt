package com.example.shanji.dev.recording

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.room.Room
import com.example.shanji.dev.data.*
import java.io.File
import java.time.Duration
import java.util.UUID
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

/** Synthetic callbacks only: no provider is started on a real device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingRouteReferenceTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var service: RecordingLocationService
    private lateinit var writer: ExecutorService
    private lateinit var sessions: ActiveSessionRepository
    private lateinit var routes: PersonalRouteRepository
    private lateinit var diagnostics: SamplingDiagnosticDispatcher
    private val sessionId = UUID.randomUUID().toString()
    private var commandId = 0
    private fun field(name: String) = RecordingLocationService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun bytes() = checkNotNull(javaClass.classLoader?.getResourceAsStream("normal_multitrack_multisegment.gpx")).use { it.readBytes() }
    private fun state() = field("currentState").get(service) as RecordingServiceState
    private fun drain() {
        repeat(2) {
            writer.submit {}.get(20, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
        diagnostics.executor.submit {}.get(20, TimeUnit.SECONDS)
    }
    private fun command(action: () -> Unit) {
        action()
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
        drain()
    }
    private fun emit() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val listener = field("locationListener").get(service) as LocationListener
        listener.onLocationChanged(Location("gps").apply {
            latitude = 30.0; longitude = 120.0; accuracy = 8f
            time = 1_790_000_000_000L
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        drain()
    }
    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        root = temp.newFolder("private")
        db = Room.inMemoryDatabaseBuilder(app, ImportDatabase::class.java).allowMainThreadQueries().build()
        sessions = ActiveSessionRepository(db, root, syncDirectory = {})
        routes = PersonalRouteRepository(db)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        field("database").set(service, db)
        field("sessions").set(service, sessions)
        field("locationManager").set(service, manager)
        writer = field("writer").get(service) as ExecutorService
        diagnostics = SamplingDiagnosticDispatcher()
        field("samplingDiagnosticDispatcher").set(service, diagnostics)
    }
    @After fun cleanup() {
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        diagnostics.close()
        assertTrue(diagnostics.executor.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        db.close()
    }

    @Test fun intentCarriesSelectionAndFirstFixCreatesAtomicSnapshot() {
        val route = routes.importValidatedGpx(bytes(), "Synthetic plan")
        val result = RecordingServiceController.start(app, sessionId, route.id, route.revision)
        assertTrue(result is RecordingRequestResult.Queued)
        val intent = checkNotNull(shadowOf(app).nextStartedService)
        assertEquals(route.id, RecordingServiceController.requestedRouteId(intent))
        assertEquals(route.revision, RecordingServiceController.requestedRouteRevision(intent))
        service.onStartCommand(intent, 0, ++commandId)
        drain()
        assertNull(db.sessions().session(sessionId))
        assertNull(routes.snapshot(sessionId))
        emit()
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertEquals(1L, db.sessions().session(sessionId)?.durablePointCount)
        val snapshot = checkNotNull(routes.snapshot(sessionId))
        assertEquals("referenced", snapshot.referenceState)
        assertEquals(route.revision, snapshot.localRevision)
        assertArrayEquals(route.gpxBytes, snapshot.gpxBytes)
        assertEquals(route.sha256, snapshot.sha256)
    }

    @Test fun pendingPauseResumeAndDuplicateStartCannotReplaceSelection() {
        val original = routes.importValidatedGpx(bytes(), "Original")
        val other = routes.importValidatedGpx(bytes(), "Other")
        command { RecordingServiceController.start(app, sessionId, original.id, original.revision) }
        command { RecordingServiceController.start(app, sessionId, other.id, other.revision) }
        command { RecordingServiceController.pause(app, sessionId) }
        command { RecordingServiceController.resume(app, sessionId) }
        emit()
        assertEquals(original.id, routes.snapshot(sessionId)?.routeId)
    }

    @Test fun staleSelectionRejectedBeforeLocationRegistration() {
        val route = routes.importValidatedGpx(bytes(), "Original")
        routes.edit(route.id, route.revision, bytes(), "Edited")
        command { RecordingServiceController.start(app, sessionId, route.id, route.revision) }
        assertEquals(RecordingStatus.FAILED, state().status)
        assertNull(field("locationListener").get(service))
        assertNull(db.sessions().session(sessionId))
        assertNull(routes.snapshot(sessionId))
    }

    @Test fun editWhileWaitingRollsBackFirstFixSessionAndSnapshot() {
        val route = routes.importValidatedGpx(bytes(), "Original")
        command { RecordingServiceController.start(app, sessionId, route.id, route.revision) }
        routes.edit(route.id, route.revision, bytes(), "Changed before fix")
        emit()
        assertEquals(RecordingStatus.FAILED, state().status)
        assertNull(db.sessions().session(sessionId))
        assertNull(routes.snapshot(sessionId))
        // Journal header precedes the DB transaction; preserving the orphan is intentional.
        assertTrue(File(root, "sessions/$sessionId/track.journal").exists())
    }

    @Test fun deletionWhileWaitingRefusesReferenceAndOrdinaryStartStillWorks() {
        val route = routes.importValidatedGpx(bytes(), "Original")
        command { RecordingServiceController.start(app, sessionId, route.id, route.revision) }
        routes.delete(route.id, route.revision)
        emit()
        assertEquals(RecordingStatus.FAILED, state().status)
        assertNull(db.sessions().session(sessionId))
        assertNull(routes.snapshot(sessionId))
        val otherSession = UUID.randomUUID().toString()
        sessions.start(otherSession)
        assertEquals("none", routes.snapshot(otherSession)?.referenceState)
    }

    @Test fun repositoryDuplicateStartPreservesExistingSnapshotAndInvalidPairDoesNotQueue() {
        val route = routes.importValidatedGpx(bytes(), "Original")
        sessions.start(sessionId, route.id, route.revision)
        sessions.start(sessionId)
        assertEquals(route.id, routes.snapshot(sessionId)?.routeId)
        assertEquals(RecordingRequestResult.StartNotAllowed,
            RecordingServiceController.start(app, routeId = route.id))
        assertNull(shadowOf(app).nextStartedService)
    }
}
