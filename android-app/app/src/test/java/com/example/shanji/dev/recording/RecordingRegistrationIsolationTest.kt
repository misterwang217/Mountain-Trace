package com.example.shanji.dev.recording

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.room.Room
import com.example.shanji.dev.data.ActiveSessionRepository
import com.example.shanji.dev.data.ImportDatabase
import com.example.shanji.dev.data.RecordedSessionFinalizer
import java.io.File
import java.time.Duration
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
import org.json.JSONObject

/** Actual service, serial writer and file database; only platform GPS callbacks are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingRegistrationIsolationTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var service: RecordingLocationService
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var writer: ExecutorService
    private lateinit var manager: LocationManager
    private val id = "00000000-0000-0000-0000-000000000083"
    private var commandId = 0
    private var diagnostics: SamplingDiagnosticDispatcher? = null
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
    private fun fix(number: Int): Location {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        return Location("gps").apply {
        latitude = 30.0
        longitude = 120.0 + number / 10_000.0
        accuracy = 5f
        time = 1_790_000_000_000L + number * 1000
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
    }

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        root = temp.newFolder("private")
        db = Room.databaseBuilder(app, ImportDatabase::class.java, File(temp.root, "registration.db").absolutePath)
            .allowMainThreadQueries().build()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        field("database").set(service, db)
        field("sessions").set(service, ActiveSessionRepository(db, root, syncDirectory = {}))
        field("locationManager").set(service, manager)
        writer = field("writer").get(service) as ExecutorService
        command { RecordingServiceController.start(app, id) }
        listener().onLocationChanged(fix(1))
        drain()
        assertEquals(1L, row().durablePointCount)
    }

    @After fun cleanup() {
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        diagnostics?.let {
            it.close()
            assertTrue(it.executor.awaitTermination(20, TimeUnit.SECONDS))
        }
        shadowOf(Looper.getMainLooper()).idle()
        db.close()
    }

    private fun pauseResume(): LocationListener {
        val old = listener()
        command { RecordingServiceController.pause(app, id) }
        assertEquals(RecordingStatus.PAUSED, state().status)
        command { RecordingServiceController.resume(app, id) }
        assertNotSame(old, listener())
        assertEquals(RecordingStatus.RECORDING, state().status)
        return old
    }

    @Test fun removedListenerCannotAppendIntoResumedSegment() {
        val old = pauseResume()
        val before = row()
        val bytes = journal()
        old.onLocationChanged(fix(2))
        drain()
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        listener().onLocationChanged(fix(3))
        drain()
        assertEquals(2L, row().durablePointCount)
        assertEquals(before.currentSegmentNo, row().currentSegmentNo)
    }

    @Test fun removedListenerCannotDisableNewRegistration() {
        val old = pauseResume()
        val current = listener()
        val before = state()
        val bytes = journal()
        old.onProviderDisabled(LocationManager.GPS_PROVIDER)
        drain()
        assertEquals(before, state())
        assertSame(current, listener())
        assertTrue(field("acceptingLocations").getBoolean(service))
        assertArrayEquals(bytes, journal())
        current.onLocationChanged(fix(2))
        drain()
        assertEquals(2L, row().durablePointCount)
    }

    @Test fun queuedSnapshotCannotWriteAfterItsRegistrationWasReplaced() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        writer.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        val before = row()
        val bytes = journal()
        try {
            listener().onLocationChanged(fix(2)) // Snapshot queued behind the barrier.
            RecordingLocationService::class.java.getDeclaredMethod("removeLocationUpdates").apply { isAccessible = true }.invoke(service)
            RecordingLocationService::class.java.getDeclaredMethod("requestLocationUpdates", String::class.java)
                .apply { isAccessible = true }.invoke(service, id)
        } finally { release.countDown() }
        drain()
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        listener().onLocationChanged(fix(3))
        drain()
        assertEquals(2L, row().durablePointCount)
    }

    @Test fun currentProviderDisabledStillStopsItsRegistrationWithoutChangingJournal() {
        val before = row()
        val bytes = journal()
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        listener().onProviderDisabled(LocationManager.GPS_PROVIDER)
        drain()
        assertEquals(RecordingStatus.GPS_PROVIDER_UNAVAILABLE, state().status)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
    }

    private fun queuedFixInterrupted(providerDisabled: Boolean) {
        val old = listener()
        val before = row()
        val bytes = journal()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        writer.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            old.onLocationChanged(fix(2))
            if (providerDisabled) {
                shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
                old.onProviderDisabled(LocationManager.GPS_PROVIDER)
            } else {
                RecordingServiceController.pause(app, id)
                service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
            }
            assertFalse(field("acceptingLocations").getBoolean(service))
            assertNull(field("locationListener").get(service))
        } finally { release.countDown() }
        drain()
        assertEquals(if (providerDisabled) RecordingStatus.GPS_PROVIDER_UNAVAILABLE else RecordingStatus.PAUSED,
            state().status)
        assertEquals(before.durablePointCount, row().durablePointCount)
        assertEquals(before.durableSequence, row().durableSequence)
        assertArrayEquals(bytes, journal())
        if (providerDisabled) assertEquals(before, row())
        assertNull(state().samplingStartedElapsedRealtimeNanos)
        assertNull(state().lastAcceptedElapsedRealtimeNanos)

        if (providerDisabled) {
            shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
            command { RecordingServiceController.refresh(app, id) }
            assertEquals(RecordingStatus.PAUSED, state().status)
            assertFalse(field("acceptingLocations").getBoolean(service))
            assertNull(field("locationListener").get(service))
            assertEquals(before, row())
        }
        old.onLocationChanged(fix(3))
        drain()
        assertArrayEquals(bytes, journal())
        command { RecordingServiceController.resume(app, id) }
        val current = listener()
        assertNotSame(old, current)
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertEquals(1, row().currentSegmentNo)
        val resumed = row()
        val resumedBytes = journal()
        val resumedState = state()
        old.onLocationChanged(fix(4))
        old.onProviderDisabled(LocationManager.GPS_PROVIDER)
        drain()
        assertEquals(resumed, row())
        assertEquals(resumedState, state())
        assertArrayEquals(resumedBytes, journal())
        assertSame(current, listener())
        current.onLocationChanged(fix(5))
        drain()
        assertEquals(2L, row().durablePointCount)
        assertEquals(2L, row().durableSequence)
        assertEquals(1, row().currentSegmentNo)
        assertNotNull(state().lastAcceptedElapsedRealtimeNanos)
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun pauseDropsQueuedFixAndLateCallbacksBeforeAndAfterExplicitResume() = queuedFixInterrupted(false)

    @Test fun gpsDisableDropsQueuedFixAndRequiresExplicitResumeAfterProviderReturns() = queuedFixInterrupted(true)

    private fun enableDiagnostics(): File {
        val file = File(temp.root, "diagnostics.jsonl")
        diagnostics = SamplingDiagnosticDispatcher()
        field("samplingDiagnosticDispatcher").set(service, diagnostics)
        field("samplingDiagnostics").set(service, SamplingDiagnosticLog(file, SystemClock.elapsedRealtimeNanos()))
        return file
    }

    @Test fun gnssDiagnosticsAreReleasedAcrossPauseResumeAndProviderDisable() {
        val registered = mutableListOf<android.location.GnssStatus.Callback>()
        val removed = mutableListOf<android.location.GnssStatus.Callback>()
        val monitor = RecordingGnssDiagnostics({ registered += it; true }, { removed += it }, SystemClock::elapsedRealtimeNanos)
        field("gnssDiagnostics").set(service, monitor)
        RecordingLocationService::class.java.getDeclaredMethod("requestLocationUpdates", String::class.java)
            .apply { isAccessible = true }.invoke(service, id)
        assertEquals(1, registered.size)
        pauseResume()
        assertEquals(2, registered.size); assertEquals(listOf(registered[0]), removed)
        val bytes = journal()
        listener().onProviderDisabled(LocationManager.GPS_PROVIDER)
        drain()
        assertEquals(registered, removed)
        assertEquals("inactive", monitor.snapshot(SystemClock.elapsedRealtimeNanos()).state)
        assertArrayEquals(bytes, journal())
    }

    @Test fun qualityLoggingDoesNotChangeCheckpointAndIgnoresRemovedListener() {
        enableDiagnostics()
        val log = field("samplingDiagnostics").get(service) as SamplingDiagnosticLog
        val file = File(temp.root, "quality.jsonl")
        field("qualityDiagnostics").set(service, LocationQualityDiagnosticLog(file, SystemClock.elapsedRealtimeNanos(), log.instanceToken))
        val old = pauseResume()
        old.onLocationChanged(fix(2))
        listener().onLocationChanged(fix(3).apply { speed = 1.5f; speedAccuracyMetersPerSecond = .5f })
        drain()
        val barrier = diagnostics!!.executor.submit {}; barrier.get(20, TimeUnit.SECONDS)
        assertEquals(2L, row().durablePointCount)
        assertEquals(1, file.readLines().size)
        val data = JSONObject(file.readLines().single())
        assertEquals(log.instanceToken, data.getString("instanceToken"))
        assertEquals(1.5, data.getDouble("speedMps"), 0.0)
        assertFalse(file.readText().contains(id))
        val blocked = temp.newFile("blocked-quality-parent")
        field("qualityDiagnostics").set(service, LocationQualityDiagnosticLog(File(blocked, "log"), 0, log.instanceToken))
        listener().onLocationChanged(fix(4))
        drain(); diagnostics!!.executor.submit {}.get(20, TimeUnit.SECONDS)
        assertEquals(3L, row().durablePointCount)
        assertTrue(diagnostics!!.stats().writeFailures >= 1)
    }

    @Test fun motionLoggingFailureCannotPreventCheckpointAndRemovedCallbackCannotWrite() {
        enableDiagnostics()
        drain(); diagnostics!!.executor.submit {}.get(20,TimeUnit.SECONDS)
        val log = field("samplingDiagnostics").get(service) as SamplingDiagnosticLog
        field("qualityDiagnostics").set(service, LocationQualityDiagnosticLog(temp.newFile("motion-quality.jsonl"),0,log.instanceToken))
        val unavailable = RecordingMotionDiagnostics({false},{},{SystemClock.elapsedRealtimeNanos()})
        unavailable.start(); field("motionDiagnostics").set(service,unavailable)
        val file=temp.newFile("motion.jsonl")
        field("motionLog").set(service,MotionDiagnosticLog(file,log.instanceToken))
        val old=pauseResume()
        old.onLocationChanged(fix(2))
        listener().onLocationChanged(fix(3));drain();diagnostics!!.executor.submit {}.get(20,TimeUnit.SECONDS)
        assertEquals(2L,row().durablePointCount);assertEquals(1,file.readLines().size)
        val entry=JSONObject(file.readLines().single());assertFalse(entry.getBoolean("positionModified"))
        assertFalse(entry.getBoolean("stationaryVerified"));assertFalse(entry.getBoolean("walkingVerified"))
        val blocked=temp.newFile("blocked-motion-parent")
        field("motionLog").set(service,MotionDiagnosticLog(File(blocked,"log"),log.instanceToken))
        listener().onLocationChanged(fix(4));drain();diagnostics!!.executor.submit {}.get(20,TimeUnit.SECONDS)
        assertEquals(3L,row().durablePointCount);assertTrue(diagnostics!!.stats().writeFailures>=1)
    }

    private fun diagnosticEvents(file: File): List<JSONObject> {
        drain()
        diagnostics!!.executor.submit {}.get(20, TimeUnit.SECONDS)
        return file.readLines().map(::JSONObject)
    }

    private fun sessionToken(session: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(("shanji-diagnostic-session/v2:" + session).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test fun completedSessionLateListenerAndCurrentCheckpointHaveSeparateDiagnosticOwners() {
        val file = enableDiagnostics()
        val old = listener()
        field("finalizer").set(service, RecordedSessionFinalizer(db, root, syncDirectory = {}))
        command { RecordingServiceController.finish(app, id) }
        assertEquals("completed", row().state)
        val nextId = "00000000-0000-0000-0000-000000000084"
        // Release the finished command owner in this harness to exercise two sessions with one logger.
        // Normal platform shutdown creates a new service instead; sampling and persistence stay real.
        field("currentSessionId").set(service, null)
        command { RecordingServiceController.start(app, nextId) }
        val current = listener()
        assertNotSame(old, current)
        old.onLocationChanged(fix(2))
        current.onLocationChanged(fix(3))
        val events = diagnosticEvents(file)
        assertEquals(1L, checkNotNull(db.sessions().session(nextId)).durablePointCount)
        assertEquals(1L, row().durablePointCount)
        val late = events.single { it.getString("event") == "CALLBACK_IGNORED" }
        assertEquals("stale_registration", late.getString("reason"))
        assertEquals(sessionToken(id), late.getString("sessionToken"))
        for (event in events.filter { it.getString("event") in setOf("LISTENER_REQUESTED", "LISTENER_REGISTERED",
                "CALLBACK_RECEIVED", "CHECKPOINT_ACCEPTED") }) {
            assertEquals(sessionToken(nextId), event.getString("sessionToken"))
        }
        assertEquals(sessionToken(id), events.single { it.getString("event") == "LISTENER_REMOVED" }.getString("sessionToken"))
        assertEquals(1, events.map { it.getString("instanceToken") }.toSet().size)
        assertFalse(file.readText().contains(id))
        assertFalse(file.readText().contains(nextId))
    }

    @Test fun otherSessionCallbackAndWriterSnapshotRetainSourceAndRemovalRetainsListenerOwner() {
        val file = enableDiagnostics()
        val old = listener()
        val epoch = field("locationRegistrationEpoch").getLong(service)
        val before = row()
        val bytes = journal()
        val nextId = "00000000-0000-0000-0000-000000000084"
        // Isolate the other_session fence without replacing the epoch or creating another listener.
        field("currentSessionId").set(service, nextId)
        old.onLocationChanged(fix(2))
        val location = fix(3)
        RecordingLocationService::class.java.getDeclaredMethod("recordLocation", String::class.java,
            Location::class.java, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, LocationQualitySnapshot::class.java).apply { isAccessible = true }
            .invoke(service, id, location, location.time, epoch, 0L, SystemClock.elapsedRealtimeNanos(), null)
        RecordingLocationService::class.java.getDeclaredMethod("removeLocationUpdates")
            .apply { isAccessible = true }.invoke(service)
        val events = diagnosticEvents(file)
        assertEquals(2, events.count { it.getString("reason") == "other_session" })
        assertTrue(events.all { it.getString("sessionToken") == sessionToken(id) })
        assertTrue(events.any { it.getString("event") == "CALLBACK_RECEIVED" })
        assertTrue(events.any { it.getString("event") == "LISTENER_REMOVED" })
        assertNull(field("listenerSessionId").get(service))
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
    }

    @Test fun queuedDiagnosticCapturesListenerSessionAndDestroyIsGlobal() {
        val file = enableDiagnostics()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            assertTrue(diagnostics!!.offer { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)); true })
            assertTrue(entered.await(20, TimeUnit.SECONDS))
            RecordingLocationService::class.java.getDeclaredMethod("removeLocationUpdates")
                .apply { isAccessible = true }.invoke(service)
            field("currentSessionId").set(service, "00000000-0000-0000-0000-000000000084")
            service.onDestroy()
        } finally { release.countDown() }
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        diagnostics!!.executor.submit {}.get(20, TimeUnit.SECONDS)
        val events = file.readLines().map(::JSONObject)
        assertEquals(sessionToken(id), events.single { it.getString("event") == "LISTENER_REMOVED" }.getString("sessionToken"))
        assertTrue(events.single { it.getString("event") == "SERVICE_DESTROYED" }.isNull("sessionToken"))
    }
}
