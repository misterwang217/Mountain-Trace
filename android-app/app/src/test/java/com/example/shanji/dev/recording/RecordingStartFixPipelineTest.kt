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
import com.example.shanji.dev.domain.track.RecordedSample
import com.example.shanji.dev.domain.track.SampleDecisionStatus
import com.example.shanji.dev.domain.track.SampleQualityPolicy
import java.io.File
import java.time.Duration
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

/** Candidate reported-accuracy policy tested locally; synthetic callbacks do not establish true GPS error. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingStartFixPipelineTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var service: RecordingLocationService
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var sessions: ActiveSessionRepository
    private lateinit var writer: ExecutorService
    private val id = "00000000-0000-0000-0000-000000000084"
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
    private fun emit(number: Int, reportedAccuracy: Float? = 8f, verticalAccuracy: Float? = null) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        listener().onLocationChanged(Location("gps").apply {
            latitude = 30.0
            longitude = 120.0 + number / 10_000.0
            if (reportedAccuracy != null) accuracy = reportedAccuracy
            if (verticalAccuracy != null) verticalAccuracyMeters = verticalAccuracy
            time = 1_790_000_000_000L + number * 1000
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        drain()
    }

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        root = temp.newFolder("private")
        db = Room.databaseBuilder(app, ImportDatabase::class.java, File(temp.root, "start-fix.db").absolutePath)
            .allowMainThreadQueries().build()
        sessions = ActiveSessionRepository(db, root, syncDirectory = {})
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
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

    private fun fixAfter(seconds: Long, number: Int, accuracy: Float = 8f) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds - 1))
        emit(number, accuracy)
    }

    @Test fun productionWarmupCreatesNoJournalUntilStableAndRetainsOnlyCurrentFix() {
        command { RecordingServiceController.start(app, id) }
        repeat(3) { fixAfter(5, it + 1) }
        assertNull(db.sessions().session(id))
        assertEquals("startup_stabilizing", state().reasonCode)
        fixAfter(5, 4)
        assertEquals(1L, row().durablePointCount)
        val entries = com.example.shanji.dev.data.SessionJournal(root, id, false).read().entries
        assertEquals(1, entries.size)
        assertEquals(120.0004, entries.single().sample.longitudeDeg, 0.0000001)
        assertNull(state().reasonCode)
        // After warm-up, the existing 20m recording policy applies.
        fixAfter(5, 5, 19f)
        assertEquals(2L, row().durablePointCount)
    }

    @Test fun pauseResumeRequiresNewWarmupAndKeepsOriginalPrefix() {
        command { RecordingServiceController.start(app, id) }
        repeat(4) { fixAfter(5, it + 1) }
        val original = journal()
        command { RecordingServiceController.pause(app, id) }
        command { RecordingServiceController.resume(app, id) }
        repeat(3) { fixAfter(5, it + 5) }
        assertEquals(1L, row().durablePointCount)
        assertArrayEquals(original, journal())
        fixAfter(5, 8)
        assertEquals(2L, row().durablePointCount)
        assertEquals(1, row().currentSegmentNo)
        assertArrayEquals(original, journal().copyOf(original.size))
    }

    @Test fun stoppingDuringWarmupDoesNotSaveAnEmptyActivity() {
        command { RecordingServiceController.start(app, id) }
        fixAfter(1, 1)
        command { RecordingServiceController.finish(app, id) }
        assertNull(db.sessions().session(id))
        assertEquals(RecordingStatus.EMPTY_STOPPED, state().status)
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun sensorStartupAndResumeCanSettleBeforeFirstDurablePoint() {
        val manager = app.getSystemService(android.hardware.SensorManager::class.java)
        val shadow = shadowOf(manager)
        val sensor = org.robolectric.shadows.ShadowSensor.newInstance(android.hardware.Sensor.TYPE_PRESSURE)
        shadow.addSensor(sensor)
        fun pressure() {
            val event = org.robolectric.shadows.ShadowSensorManager.createSensorEvent(1).apply {
                this.sensor = sensor
                timestamp = SystemClock.elapsedRealtimeNanos()
                values[0] = 1013.25f
            }
            shadow.sendSensorEventToListeners(event, sensor)
        }
        command { RecordingServiceController.start(app, id) }
        // The immediate GPS callback has no pressure yet and must not become the first point.
        fixAfter(1, 1)
        repeat(3) { pressure(); fixAfter(5, it + 2) }
        assertEquals(1L, row().durablePointCount)
        command { RecordingServiceController.pause(app, id) }
        command { RecordingServiceController.resume(app, id) }
        fixAfter(1, 5)
        repeat(3) { pressure(); fixAfter(5, it + 6) }
        val samples = com.example.shanji.dev.data.SessionJournal(root, id, false).read().entries.map { it.sample }
        assertEquals(2, samples.size)
        assertTrue(samples.all { it.pressure != null })
        assertTrue(samples.all { it.elapsedRealtimeNanos >= it.pressure!!.elapsedRealtimeNanos })
    }
}
