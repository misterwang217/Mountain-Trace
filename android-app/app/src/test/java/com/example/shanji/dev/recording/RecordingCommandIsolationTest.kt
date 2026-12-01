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
import com.example.shanji.dev.domain.track.RecordedSample
import com.example.shanji.dev.domain.track.SampleQualityPolicy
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

/** Real service, Room, journal and finalizer; GPS observations alone are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingCommandIsolationTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var service: RecordingLocationService
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var writer: ExecutorService
    private val a = "00000000-0000-0000-0000-000000000192"
    private val b = "00000000-0000-0000-0000-000000000193"
    private var commandId = 0
    private fun field(name: String) = RecordingLocationService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun listener() = field("locationListener").get(service) as? LocationListener
    private fun state() = field("currentState").get(service) as RecordingServiceState
    private fun foreground() = field("foregroundStarted").getBoolean(service)
    private fun row(id: String = a) = checkNotNull(db.sessions().session(id))
    private fun journal(id: String = a) = File(root, row(id).journalRelativePath)
    private fun drain() {
        repeat(2) {
            writer.submit {}.get(20, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private fun dispatch(action: () -> Unit) {
        action()
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
    }
    private fun command(action: () -> Unit) { dispatch(action); drain() }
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
        db = Room.databaseBuilder(app, ImportDatabase::class.java, File(temp.root, "commands.db").absolutePath)
            .allowMainThreadQueries().build()
        val sessions = ActiveSessionRepository(db, root, syncDirectory = {})
        val finalizer = RecordedSessionFinalizer(db, root, syncDirectory = {})
        val started = sessions.start(b)
        val recording = sessions.beginRecording(b, started.revision)
        sessions.appendCheckpoint(b, recording.revision, RecordedSample(b, 1, 0, 31.0, 121.0,
            1_790_000_000_000L, 1_000_000_000L, "gps", 5.0, null, null, 1_790_000_000_000L), SampleQualityPolicy())
        finalizer.complete(b, row(b).revision)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        field("database").set(service, db)
        field("sessions").set(service, sessions)
        field("finalizer").set(service, finalizer)
        field("locationManager").set(service, manager)
        writer = field("writer").get(service) as ExecutorService
        command { RecordingServiceController.start(app, a) }
        checkNotNull(listener()).onLocationChanged(fix(1)); drain()
        assertEquals(1L, row().durablePointCount)
        assertTrue(foreground())
    }

    @After fun cleanup() {
        if (::service.isInitialized) {
            service.onDestroy()
            assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
        }
        if (::db.isInitialized) db.close()
    }

    private fun wrongSessionCommand(finishing: Boolean) {
        val original = listener()
        val beforeA = row()
        val beforeB = row(b)
        val beforeJournalA = journal().readBytes()
        val beforeJournalB = journal(b).readBytes()
        val oldActivity = db.imports().activity(b)
        val oldAsset = db.imports().asset(b)
        val oldSummary = db.imports().summary(b)
        val oldGpx = File(root, checkNotNull(beforeB.finalRelativePath)).readBytes()
        val epoch = field("locationRegistrationEpoch").getLong(service)
        command {
            if (finishing) RecordingServiceController.finish(app, b)
            else RecordingServiceController.pause(app, b)
        }
        assertSame("Other-session command must not remove A's listener", original, listener())
        assertEquals(epoch, field("locationRegistrationEpoch").getLong(service))
        assertEquals(a, state().sessionId)
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertTrue(foreground())
        assertEquals(beforeA, row()); assertEquals(beforeB, row(b))
        assertArrayEquals(beforeJournalA, journal().readBytes())
        assertArrayEquals(beforeJournalB, journal(b).readBytes())
        assertEquals(oldActivity, db.imports().activity(b)); assertEquals(oldAsset, db.imports().asset(b))
        assertEquals(oldSummary, db.imports().summary(b))
        assertArrayEquals(oldGpx, File(root, checkNotNull(beforeB.finalRelativePath)).readBytes())
        checkNotNull(listener()).onLocationChanged(fix(2)); drain()
        assertEquals(2L, row().durablePointCount)
        assertArrayEquals(beforeJournalA, journal().readBytes().copyOf(beforeJournalA.size))
    }

    @Test fun otherPauseKeepsOwner() = wrongSessionCommand(false)
    @Test fun otherFinishKeepsOwner() = wrongSessionCommand(true)

    @Test fun missingFinishKeepsOwner() {
        val original = listener()
        val before = row()
        val bytes = journal().readBytes()
        val invalid = android.content.Intent(app, RecordingLocationService::class.java)
            .setAction(RecordingServiceController.actionFinish())
        service.onStartCommand(invalid, 0, ++commandId); drain()
        assertEquals(a, state().sessionId)
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertSame(original, listener())
        assertTrue(foreground())
        assertEquals(before, row()); assertArrayEquals(bytes, journal().readBytes())
        checkNotNull(listener()).onLocationChanged(fix(2)); drain()
        assertEquals(2L, row().durablePointCount)
    }

    @Test fun finishRefreshReleasesForeground() {
        dispatch { RecordingServiceController.finish(app, a) }
        // Let the real writer complete the activity and enqueue its stop, keeping main paused.
        writer.submit {}.get(20, TimeUnit.SECONDS)
        assertEquals("completed", row().state)
        val completed = row()
        val saved = db.imports().activity(a)
        val bytes = journal().readBytes()
        dispatch { RecordingServiceController.refresh(app, a) }
        drain()
        assertFalse("Completed finish followed by refresh must release foreground", foreground())
        assertEquals(RecordingStatus.COMPLETED, state().status)
        assertEquals(completed, row()); assertEquals(saved, db.imports().activity(a))
        assertArrayEquals(bytes, journal().readBytes())
    }

    @Test fun oldStopKeepsNewForeground() {
        command { RecordingServiceController.pause(app, a) }
        val before = journal().readBytes()
        val stopping = RecordingLocationService::class.java.getDeclaredMethod("stopAfterCommand", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        // Queue the actual production Handler callback without executing it yet.
        stopping.invoke(service, commandId, true)
        dispatch { RecordingServiceController.resume(app, a) }
        assertTrue(foreground())
        drain()
        assertTrue("An old stop callback must not remove the new resume foreground", foreground())
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertArrayEquals(before, journal().readBytes())
        checkNotNull(listener()).onLocationChanged(fix(2)); drain()
        assertEquals(2L, row().durablePointCount)
        assertArrayEquals(before, journal().readBytes().copyOf(before.size))
    }

    @Test fun coldInspectKeepsNewResume() {
        command { RecordingServiceController.pause(app, a) }
        val before = journal().readBytes()
        val oldB = row(b)
        service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        // A real new service owns no session yet; the existing paused Room row/journal survive.
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        field("database").set(service, db)
        field("sessions").set(service, ActiveSessionRepository(db, root, syncDirectory = {}))
        field("finalizer").set(service, RecordedSessionFinalizer(db, root, syncDirectory = {}))
        field("locationManager").set(service, app.getSystemService(LocationManager::class.java))
        writer = field("writer").get(service) as ExecutorService
        assertNull(field("currentSessionId").get(service))
        assertNull(listener())
        assertFalse(foreground())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocker = writer.submit {
            entered.countDown()
            check(release.await(20, TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(20, TimeUnit.SECONDS))
            // INSPECT was eligible in the cold service, but has not reached its writer check.
            dispatch { RecordingServiceController.inspectRecovery(app, a) }
            dispatch { RecordingServiceController.resume(app, a) }
            assertTrue("New RESUME must actually promote before old INSPECT runs", foreground())
            assertEquals(RecordingStatus.STARTING, state().status)
        } finally {
            release.countDown()
        }
        blocker.get(20, TimeUnit.SECONDS)
        // Drain the old inspection and the new resume with main paused: any old stop is enqueued
        // after the promotion above, unlike the separate pre-enqueued Handler regression.
        writer.submit {}.get(20, TimeUnit.SECONDS)
        assertTrue(foreground())
        drain()
        assertTrue("Late INSPECT stop must not revoke new RESUME foreground", foreground())
        assertEquals(a, state().sessionId)
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertNotNull(listener())
        assertEquals(1L, row().durablePointCount)
        assertArrayEquals(before, journal().readBytes())
        assertEquals(oldB, row(b))
        checkNotNull(listener()).onLocationChanged(fix(2)); drain()
        assertEquals(2L, row().durablePointCount)
        assertArrayEquals(before, journal().readBytes().copyOf(before.size))
    }

    @Test fun coldDirectCommandsStopIdleService() {
        command { RecordingServiceController.pause(app, a) }
        val beforeA = row()
        val beforeB = row(b)
        val bytesA = journal().readBytes()
        val bytesB = journal(b).readBytes()
        val oldGpx = File(root, checkNotNull(beforeB.finalRelativePath)).readBytes()
        val activities = db.imports().activities()
        val assets = db.imports().assets().sortedBy { it.id }
        val summaryB = db.imports().summary(b)
        fun counts() = listOf("active_sessions", "activities", "track_assets", "track_summaries").map { table ->
            db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use { cursor ->
                check(cursor.moveToFirst()); cursor.getLong(0)
            }
        }
        val oldCounts = counts()
        for (finishing in listOf(false, true)) {
            service.onDestroy()
            assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
            // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
            service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
            field("database").set(service, db)
            field("sessions").set(service, ActiveSessionRepository(db, root, syncDirectory = {}))
            field("finalizer").set(service, RecordedSessionFinalizer(db, root, syncDirectory = {}))
            field("locationManager").set(service, app.getSystemService(LocationManager::class.java))
            writer = field("writer").get(service) as ExecutorService
            assertNull(field("currentSessionId").get(service))
            assertNull(listener()); assertFalse(foreground())
            assertFalse(shadowOf(service).isStoppedBySelf)
            command {
                if (finishing) RecordingServiceController.finish(app, a)
                else RecordingServiceController.pause(app, a)
            }
            // ShadowService's actual stopSelfResult API records the requested command ID.
            assertTrue("Rejected cold command must stop the idle started service", shadowOf(service).isStoppedBySelf)
            assertEquals(commandId, shadowOf(service).stopSelfResultId)
            assertNull(field("currentSessionId").get(service))
            assertNull(listener()); assertFalse(foreground())
            assertEquals(beforeA, row()); assertEquals(beforeB, row(b))
            assertArrayEquals(bytesA, journal().readBytes()); assertArrayEquals(bytesB, journal(b).readBytes())
            assertArrayEquals(oldGpx, File(root, checkNotNull(beforeB.finalRelativePath)).readBytes())
            assertEquals(activities, db.imports().activities())
            assertEquals(assets, db.imports().assets().sortedBy { it.id })
            assertEquals(summaryB, db.imports().summary(b)); assertEquals(oldCounts, counts())
        }
    }
}
