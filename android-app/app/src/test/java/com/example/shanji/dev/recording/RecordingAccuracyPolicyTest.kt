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
class RecordingAccuracyPolicyTest {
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
    private fun emit(number: Int, reportedAccuracy: Float?, verticalAccuracy: Float? = null) {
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
        db = Room.databaseBuilder(app, ImportDatabase::class.java, File(temp.root, "accuracy.db").absolutePath)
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

    @Test fun firstReceiptWithoutAccuracyWaitsWithoutCreatingSession() {
        command { RecordingServiceController.start(app, id) }
        emit(1, null)
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertEquals("horizontal_accuracy_missing", state().reasonCode)
        assertNull(db.sessions().session(id))
        assertNull(db.sessions().active())
    }

    @Test fun firstReceiptAboveCandidateAccuracyWaitsWithoutCreatingSession() {
        command { RecordingServiceController.start(app, id) }
        emit(1, 21f)
        assertEquals(RecordingStatus.WAITING_FOR_FIRST_FIX, state().status)
        assertEquals("horizontal_accuracy", state().reasonCode)
        assertEquals(21.0, state().latestHorizontalAccuracyM!!, 0.0)
        assertNull(db.sessions().session(id))
        assertNull(db.sessions().active())
    }

    @Test fun exactCandidateBoundaryAcceptsFirstReceipt() {
        command { RecordingServiceController.start(app, id) }
        emit(1, 20f, 13.4f)
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertEquals(13.4, state().latestVerticalAccuracyM!!, 0.001)
        assertEquals(1L, row().durablePointCount)
        val policy = field("samplePolicy").get(service) as SampleQualityPolicy
        assertNotNull(policy.maxHorizontalAccuracyM)
        assertEquals(20.0, policy.maxHorizontalAccuracyM!!, 0.0)
        assertTrue(policy.parameterVersion.contains("candidate"))
        assertNull(policy.maximumSpeedMps)
        assertNull(policy.minimumIntervalMs)
    }

    @Test fun badLaterReceiptDoesNotChangeJournalAndGoodReceiptContinues() {
        command { RecordingServiceController.start(app, id) }
        emit(1, 8f)
        val before = row()
        val bytes = journal()
        emit(2, 251.63f)
        assertEquals("horizontal_accuracy", state().reasonCode)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        emit(3, null)
        assertEquals("horizontal_accuracy_missing", state().reasonCode)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        emit(4, 12f)
        assertEquals(2L, row().durablePointCount)
        assertEquals(2L, row().durableSequence)
        assertEquals(before.currentSegmentNo, row().currentSegmentNo)
        assertNull(state().reasonCode)
    }

    @Test fun resumingLegacyJournalPreservesLowAccuracyPointAndAppliesCandidateOnlyToNewReceipts() {
        val recording = sessions.beginRecording(id, sessions.start(id).revision)
        val legacy = RecordedSample(id, 1, 0, 30.0, 120.0, 1_790_000_000_000L,
            1_000_000_000L, "gps", 251.63, null, null, 1_790_000_000_050L)
        assertEquals(SampleDecisionStatus.ACCEPTED, sessions.appendCheckpoint(id, recording.revision,
            legacy, SampleQualityPolicy(parameterVersion = "foreground-gps/0.1-draft")).status)
        sessions.pause(id, row().revision)
        val bytes = journal()
        command { RecordingServiceController.resume(app, id) }
        assertEquals(1L, row().durablePointCount)
        assertArrayEquals(bytes, journal())
        val resumed = row()
        emit(2, 21f)
        assertEquals(resumed, row())
        assertArrayEquals(bytes, journal())
        emit(3, 20f)
        assertEquals(2L, row().durablePointCount)
        assertArrayEquals(bytes, journal().copyOf(bytes.size))
    }
}
