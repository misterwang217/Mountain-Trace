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
import com.example.shanji.dev.data.ActiveSessionRepository
import com.example.shanji.dev.data.ImportDatabase
import com.example.shanji.dev.domain.track.RecordedSample
import com.example.shanji.dev.domain.track.SampleDecisionStatus
import com.example.shanji.dev.domain.track.SampleQualityPolicy
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.CountDownLatch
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

/** Actual service callback timing fences; all locations are synthetic and never prove physical accuracy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingObservationFreshnessTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var service: RecordingLocationService
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var sessions: ActiveSessionRepository
    private lateinit var writer: ExecutorService
    private val id = "00000000-0000-0000-0000-000000000085"
    private var commandId = 0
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
    private fun emit(capturedNanos: Long, mock: Boolean = false) {
        listener().onLocationChanged(Location("gps").apply {
            latitude = 30.0
            longitude = 120.0
            accuracy = 8f
            time = 1_790_000_000_000L
            elapsedRealtimeNanos = capturedNanos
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
        db = Room.databaseBuilder(app, ImportDatabase::class.java, File(temp.root, "freshness.db").absolutePath)
            .allowMainThreadQueries().build()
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
        field("locationManager").set(service, manager)
        writer = field("writer").get(service) as ExecutorService
    }

    @After fun cleanup() {
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        db.close()
    }

    @Test fun preRegistrationCachedFirstReceiptCannotCreateSession() {
        val cached = SystemClock.elapsedRealtimeNanos()
        tick()
        command { RecordingServiceController.start(app, id) }
        tick()
        emit(cached)
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertEquals("location_observation_time", state().reasonCode)
        assertNull(db.sessions().session(id))
        emit(SystemClock.elapsedRealtimeNanos())
        assertEquals(1L, row().durablePointCount)
    }

    @Test fun futureDatedFirstReceiptCannotCreateSession() {
        command { RecordingServiceController.start(app, id) }
        emit(SystemClock.elapsedRealtimeNanos() + 1_000_000_000L)
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertEquals("location_observation_time", state().reasonCode)
        assertNull(db.sessions().session(id))
    }

    @Test fun mockFirstReceiptCannotCreateSession() {
        command { RecordingServiceController.start(app, id) }
        emit(SystemClock.elapsedRealtimeNanos(), mock = true)
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertEquals("mock_location", state().reasonCode)
        assertNull(db.sessions().session(id))
    }

    @Test fun resumedRegistrationRejectsPreviousPeriodFixWithoutChangingJournal() {
        command { RecordingServiceController.start(app, id) }
        tick()
        emit(SystemClock.elapsedRealtimeNanos())
        val cached = SystemClock.elapsedRealtimeNanos()
        command { RecordingServiceController.pause(app, id) }
        tick()
        command { RecordingServiceController.resume(app, id) }
        val before = row()
        val bytes = journal()
        emit(cached)
        assertEquals("location_observation_time", state().reasonCode)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        tick()
        emit(SystemClock.elapsedRealtimeNanos())
        assertEquals(2L, row().durablePointCount)
    }

    @Test fun mockLaterReceiptCannotChangeJournalAndFreshReceiptContinues() {
        command { RecordingServiceController.start(app, id) }
        tick()
        emit(SystemClock.elapsedRealtimeNanos())
        val before = row()
        val bytes = journal()
        val previousElapsed = field("previousElapsedRealtimeNanos").get(service)
        tick()
        emit(SystemClock.elapsedRealtimeNanos(), mock = true)
        assertEquals("mock_location", state().reasonCode)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        assertEquals(previousElapsed, field("previousElapsedRealtimeNanos").get(service))
        tick()
        emit(SystemClock.elapsedRealtimeNanos())
        assertEquals(2L, row().durablePointCount)
    }

    @Test fun queuedFutureReceiptIsComparedWithCallbackReceiptTimeRatherThanWriterExecutionTime() {
        command { RecordingServiceController.start(app, id) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        writer.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            listener().onLocationChanged(Location("gps").apply {
                latitude = 30.0
                longitude = 120.0
                accuracy = 8f
                time = 1_790_000_000_000L
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() + 1_000_000_000L
            })
            tick()
            tick() // The queued fix is now older than writer execution, but was future-dated at receipt.
        } finally { release.countDown() }
        drain()
        assertEquals("location_observation_time", state().reasonCode)
        assertNull(db.sessions().session(id))
        emit(SystemClock.elapsedRealtimeNanos())
        assertEquals(1L, row().durablePointCount)
    }

    @Test fun rejectedFutureTimeDoesNotContaminateNextReportedInterval() {
        command { RecordingServiceController.start(app, id) }
        tick()
        emit(SystemClock.elapsedRealtimeNanos())
        val before = row()
        val bytes = journal()
        val previousElapsed = field("previousElapsedRealtimeNanos").get(service)
        emit(SystemClock.elapsedRealtimeNanos() + 100_000_000_000L)
        assertEquals("location_observation_time", state().reasonCode)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        assertEquals(previousElapsed, field("previousElapsedRealtimeNanos").get(service))
        tick()
        emit(SystemClock.elapsedRealtimeNanos())
        assertEquals(2L, row().durablePointCount)
        assertEquals(1000L, state().lastSampleIntervalMs)
    }

    @Test fun permissionRevocationTakesPrecedenceOverMockReceipt() {
        command { RecordingServiceController.start(app, id) }
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        emit(SystemClock.elapsedRealtimeNanos(), mock = true)
        assertEquals(RecordingStatus.PERMISSION_REQUIRED, state().status)
        assertEquals("LOCATION_ACCESS_REVOKED", state().reasonCode)
        assertNull(db.sessions().session(id))
        assertFalse(field("acceptingLocations").getBoolean(service))
    }

    @Test fun acceptedAgeIsCheckpointBasedAndResumeStartsANewTimingWindow() {
        command { RecordingServiceController.start(app, id) }
        val started = state().samplingStartedElapsedRealtimeNanos
        assertNotNull(started)
        assertNull(state().lastAcceptedElapsedRealtimeNanos)
        tick()
        val acceptedAt = SystemClock.elapsedRealtimeNanos()
        emit(acceptedAt)
        assertEquals(acceptedAt, state().lastAcceptedElapsedRealtimeNanos)
        val before = row()
        val bytes = journal()
        tick()
        emit(SystemClock.elapsedRealtimeNanos(), mock = true)
        assertEquals(acceptedAt, state().lastAcceptedElapsedRealtimeNanos)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        command { RecordingServiceController.pause(app, id) }
        assertNull(state().samplingStartedElapsedRealtimeNanos)
        assertNull(state().lastAcceptedElapsedRealtimeNanos)
        tick()
        command { RecordingServiceController.resume(app, id) }
        assertTrue(state().samplingStartedElapsedRealtimeNanos!! > started!!)
        assertNull(state().lastAcceptedElapsedRealtimeNanos)
        assertEquals(before.durablePointCount, row().durablePointCount)
        tick()
        val next = SystemClock.elapsedRealtimeNanos()
        emit(next)
        assertEquals(next, state().lastAcceptedElapsedRealtimeNanos)
        assertEquals(2L, row().durablePointCount)
    }
}


