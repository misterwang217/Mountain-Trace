package com.example.shanji.dev.recording

import android.Manifest
import android.app.Application
import android.content.pm.ApplicationInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.room.Room
import com.example.shanji.dev.data.ActiveSessionRepository
import com.example.shanji.dev.data.ImportDatabase
import com.example.shanji.dev.data.SessionJournal
import com.example.shanji.dev.recording.startup.*
import java.io.File
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real Service/Handler, recorder writer, Room and journal; synthetic GPS and injected sidecar ACKs.
 * Does not verify Android sidecar fsync, field GPS accuracy or complete source-stream coverage.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordingStartupObservationServiceTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var service: RecordingLocationService
    private lateinit var db: ImportDatabase
    private lateinit var root: File
    private lateinit var writer: ExecutorService
    private lateinit var startupWriter: ThreadPoolExecutor
    private val retained = Collections.synchronizedList(mutableListOf<StartupObservation>())
    private val id = "00000000-0000-0000-0000-000000000231"
    private var commandId = 0
    private var originalFlags = 0
    private var storageFails = false
    private var destroyed = false
    private fun field(name: String) = RecordingLocationService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun listener() = field("locationListener").get(service) as LocationListener
    private fun state() = field("currentState").get(service) as RecordingServiceState
    private fun snapshot() = (field("startupRuntime").get(service) as StartupObservationRuntime).snapshot
    private fun row() = checkNotNull(db.sessions().session(id))
    private fun journal() = File(root, row().journalRelativePath).readBytes()
    private fun samples() = SessionJournal(root, id, createIfMissing = false).read().entries.map { it.sample }
    private fun drain() {
        repeat(3) {
            writer.submit {}.get(20, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            startupWriter.submit {}.get(20, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
    private fun advance(seconds: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
        drain()
    }
    private fun command(action: () -> Unit) {
        action()
        service.onStartCommand(checkNotNull(shadowOf(app).nextStartedService), 0, ++commandId)
        drain()
    }
    private fun fix(longitude: Double = 120.0, mock: Boolean = false) = Location("gps").apply {
        latitude = 30.0
        this.longitude = longitude
        accuracy = 8f
        time = 1_790_000_000_000L + SystemClock.elapsedRealtime()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        if (mock) javaClass.getDeclaredMethod("setIsFromMockProvider", Boolean::class.javaPrimitiveType).invoke(this, true)
    }
    private fun emit(location: Location) {
        listener().onLocationChanged(location)
        drain()
    }

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_DEBUGGABLE
        root = temp.newFolder("private")
        db = Room.databaseBuilder(app, ImportDatabase::class.java, File(temp.root, "startup-service.db").absolutePath)
            .allowMainThreadQueries().build()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        field("database").set(service, db)
        field("sessions").set(service, ActiveSessionRepository(db, root, syncDirectory = {}))
        field("locationManager").set(service, manager)
        writer = field("writer").get(service) as ExecutorService
        startupWriter = field("startupWriter").get(service) as ThreadPoolExecutor
        service.startupAppendFactory = { token, guard ->
            val append: (StartupObservation) -> StartupStoreAppendResult = { observation ->
                check(guard(token))
                retained += observation
                if (storageFails) StartupStoreAppendResult(StartupStoreStatus.UNAVAILABLE, "INJECTED_STORAGE_FAILURE")
                else StartupStoreAppendResult(StartupStoreStatus.ACKNOWLEDGED, "INJECTED_ACK",
                    StartupObservationWriteAck(token, observation.identity, observation.identity.ordinal + 1, 1))
            }
            append
        }
    }

    @After fun cleanup() {
        if (!destroyed) service.onDestroy()
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        assertTrue(startupWriter.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        db.close()
        app.applicationInfo.flags = originalFlags
    }

    @Test fun firstObservationTimingIsPublishedForExactWindowAndClearedOnInvalidScope() {
        command { RecordingServiceController.start(app, id) }
        assertNull(state().startupFirstObservationOrdinal)
        assertNull(state().startupStatePublishedElapsedNanos)
        advance(1)
        emit(fix())
        val timing = snapshot()
        val visible = state()
        assertEquals(0L, visible.startupFirstObservationOrdinal)
        assertEquals(timing.firstObservationReceivedElapsedNanos, visible.startupFirstReceivedElapsedNanos)
        assertEquals(timing.firstObservationAckElapsedNanos, visible.startupFirstAckElapsedNanos)
        assertNotNull(visible.startupStatePublishedElapsedNanos)
        val broadcast = shadowOf(app).broadcastIntents.last { it.action == RecordingServiceState.ACTION_STATE_CHANGED }
        assertEquals(visible, RecordingServiceState.fromBroadcastIntent(broadcast))
        val decorate = RecordingLocationService::class.java.getDeclaredMethod("withStartupObservation", RecordingServiceState::class.java)
            .apply { isAccessible = true }
        val same = decorate.invoke(service, visible) as RecordingServiceState
        assertEquals(visible.startupFirstObservationOrdinal, same.startupFirstObservationOrdinal)
        assertNull(same.startupStatePublishedElapsedNanos)
        listOf(visible.copy(sessionId = "other"), visible.copy(segmentIndex = visible.segmentIndex + 1)).forEach {
            val cleared = decorate.invoke(service, it) as RecordingServiceState
            assertNull(cleared.startupFirstObservationOrdinal); assertNull(cleared.startupFirstReceivedElapsedNanos)
            assertNull(cleared.startupFirstAckElapsedNanos); assertNull(cleared.startupStatePublishedElapsedNanos)
        }
        field("locationRegistrationEpoch").setLong(service, visible.currentRegistrationEpoch!! + 1L)
        val stale = decorate.invoke(service, visible) as RecordingServiceState
        assertNull(stale.startupFirstObservationOrdinal); assertNull(stale.startupFirstReceivedElapsedNanos)
        assertNull(stale.startupFirstAckElapsedNanos); assertNull(stale.startupStatePublishedElapsedNanos)
        val runtime = field("startupRuntime").get(service)
        field("startupRuntime").set(service, null)
        val disabled = decorate.invoke(service, visible) as RecordingServiceState
        assertNull(disabled.startupFirstObservationOrdinal); assertNull(disabled.startupFirstReceivedElapsedNanos)
        assertNull(disabled.startupFirstAckElapsedNanos); assertNull(disabled.startupStatePublishedElapsedNanos)
        field("startupRuntime").set(service, runtime)
        field("locationRegistrationEpoch").setLong(service, visible.currentRegistrationEpoch!!)
    }

    @Test fun zeroGpsHandlerDeadlineFallsBackAtTwentySecondsWithoutCreatingActivityOrSession() {
        command { RecordingServiceController.start(app, id) }
        assertEquals(StartupObservationState.OBSERVING, snapshot().observation.observationState)
        advance(19)
        assertFalse(snapshot().closed)
        assertNull(db.sessions().session(id))
        advance(1)
        assertTrue(snapshot().closed)
        assertEquals(StartupObservationState.UNCONFIRMED_FALLBACK, snapshot().observation.observationState)
        assertEquals("NO_GPS_CALLBACK_EXPLICIT_TIMEOUT", snapshot().reason)
        assertEquals(0, snapshot().receivedCount)
        assertEquals(0, snapshot().ackCount)
        assertTrue(retained.isEmpty())
        assertNull(db.sessions().session(id))
        assertTrue(db.imports().activities().isEmpty())
        assertFalse(File(root, "sessions/$id").exists())
    }

    @Test fun pauseResumeIsolatesOldHandlerDeadlineAndRemovedGpsCallbackFromNewWindow() {
        command { RecordingServiceController.start(app, id) }
        advance(1)
        emit(fix())
        val old = listener()
        val first = checkNotNull(snapshot().window)
        advance(9)
        command { RecordingServiceController.pause(app, id) }
        command { RecordingServiceController.resume(app, id) }
        val resumed = checkNotNull(snapshot().window)
        assertTrue(resumed.registrationEpoch > first.registrationEpoch)
        assertEquals(1, resumed.segmentIndex)
        val before = row()
        val bytes = journal()
        val oldRetainedCount = retained.size
        advance(10) // Original registration's deadline, only ten seconds into the resumed window.
        old.onLocationChanged(fix(120.0001))
        drain()
        assertEquals(resumed, snapshot().window)
        assertFalse(snapshot().closed)
        assertEquals(StartupObservationState.OBSERVING, snapshot().observation.observationState)
        assertEquals(0, snapshot().receivedCount)
        assertEquals(oldRetainedCount, retained.size)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        emit(fix(120.0002))
        assertEquals(2L, row().durablePointCount)
        val latest = retained.last()
        assertEquals(resumed.registrationEpoch, latest.identity.registrationEpoch)
        assertEquals(0L, latest.identity.ordinal)
        assertEquals(1, latest.segmentIndex)
        advance(10)
        assertTrue(snapshot().closed)
        assertEquals(resumed, snapshot().window)
    }

    @Test fun originalRecorderRejectionAndCoordinatesAreRetainedWithoutChangingJournal() {
        command { RecordingServiceController.start(app, id) }
        advance(1)
        val accepted = fix(120.000031)
        emit(accepted)
        val before = row()
        val bytes = journal()
        advance(1)
        val rejected = fix(120.123456, mock = true)
        emit(rejected)
        assertEquals("mock_location", state().reasonCode)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        assertEquals(2, retained.size)
        val acceptedFact = retained[0]
        val rejectedFact = retained[1]
        assertEquals(StartupInputDisposition.OBSERVED, acceptedFact.disposition)
        assertEquals("CHECKPOINT_ACCEPTED", acceptedFact.sourceReason)
        assertEquals(StartupInputDisposition.REJECTED, rejectedFact.disposition)
        assertEquals("mock_location", rejectedFact.sourceReason)
        assertTrue(rejectedFact.isMock)
        assertEquals(rejected.latitude, checkNotNull(rejectedFact.latitudeDeg), 0.0)
        assertEquals(rejected.longitude, checkNotNull(rejectedFact.longitudeDeg), 0.0)
        assertEquals(rejected.elapsedRealtimeNanos, rejectedFact.observedElapsedNanos)
        assertEquals(rejected.time, rejectedFact.observedAtUtcMillis)
        val durable = samples().single()
        assertEquals(accepted.latitude, durable.latitudeDeg, 0.0)
        assertEquals(accepted.longitude, durable.longitudeDeg, 0.0)
        assertEquals(accepted.elapsedRealtimeNanos, durable.elapsedRealtimeNanos)
        assertEquals(2, snapshot().ackCount)
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun independentStorageFailureCannotChangeRecorderAcceptanceOrRejectedJournalBytes() {
        storageFails = true
        command { RecordingServiceController.start(app, id) }
        advance(1)
        val first = fix()
        emit(first)
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertEquals(1L, row().durablePointCount)
        assertEquals(StartupRuntimeRetention.UNAVAILABLE, snapshot().retentionStatus)
        assertEquals(0, snapshot().ackCount)
        assertEquals("INJECTED_STORAGE_FAILURE", snapshot().reason)
        val before = row()
        val bytes = journal()
        advance(1)
        emit(fix(120.1, mock = true))
        assertEquals("mock_location", state().reasonCode)
        assertEquals(before, row())
        assertArrayEquals(bytes, journal())
        advance(1)
        val second = fix(120.0001)
        emit(second)
        assertEquals(2L, row().durablePointCount)
        assertEquals(2L, row().durableSequence)
        assertEquals(listOf(first.longitude, second.longitude), samples().map { it.longitudeDeg })
        assertEquals(listOf(StartupInputDisposition.OBSERVED, StartupInputDisposition.REJECTED,
            StartupInputDisposition.OBSERVED), retained.map { it.disposition })
        assertEquals(StartupRuntimeRetention.UNAVAILABLE, snapshot().retentionStatus)
        assertEquals(0, snapshot().ackCount)
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun permissionRevocationDropsQueuedRecorderLocationAndPreventsSidecarAppend() {
        command { RecordingServiceController.start(app, id) }
        advance(1)
        emit(fix())
        val before = row()
        val bytes = journal()
        val retainedBefore = retained.toList()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        writer.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        try {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            listener().onLocationChanged(fix(120.0001)) // Captured at receipt, queued before OS access is revoked.
            assertEquals(1, snapshot().pendingCount)
            shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        } finally { release.countDown() }
        drain()
        assertEquals(RecordingStatus.PERMISSION_REQUIRED, state().status)
        assertEquals("LOCATION_ACCESS_REVOKED", state().reasonCode)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertTrue(snapshot().closed)
        assertEquals(before.durablePointCount, row().durablePointCount)
        assertEquals(before.durableSequence, row().durableSequence)
        assertArrayEquals(bytes, journal())
        assertEquals(retainedBefore, retained.toList())
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun sidecarSnapshotReadsRecorderStateInsidePublicationLockWithoutRollingBackCheckpoint() {
        command { RecordingServiceController.start(app, id) }
        val runtime = field("startupRuntime").get(service) as StartupObservationRuntime
        val callbackField = StartupObservationRuntime::class.java.getDeclaredField("onSnapshot").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val callback = callbackField.get(runtime) as (StartupObservationRuntimeSnapshot) -> Unit
        val lock = field("publicationLock").get(service)
        val callbackSnapshot = snapshot()
        val entered = CountDownLatch(1)
        val worker = Thread({ entered.countDown(); callback(callbackSnapshot) }, "startup-publication-race-test")
        val newer = state().copy(status = RecordingStatus.RECORDING, durablePointCount = 5,
            durableSequence = 5, reasonCode = "NEWER_CHECKPOINT")
        try {
            synchronized(lock) {
                worker.start()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (worker.state != Thread.State.BLOCKED && worker.isAlive && System.nanoTime() < limit) {
                    Thread.sleep(1)
                }
                assertEquals("Snapshot callback must block before reading currentState", Thread.State.BLOCKED, worker.state)
                RecordingLocationService::class.java.getDeclaredMethod("publish", RecordingServiceState::class.java)
                    .apply { isAccessible = true }.invoke(service, newer)
                assertEquals(5L, state().durablePointCount)
            }
        } finally { worker.join(2000) }
        assertFalse("Snapshot callback did not finish after publication lock release", worker.isAlive)
        assertEquals(5L, state().durablePointCount)
        assertEquals(5L, state().durableSequence)
        assertEquals(RecordingStatus.RECORDING, state().status)
        assertEquals("NEWER_CHECKPOINT", state().reasonCode)
        // This race test publishes state only; it never injects recorder rows or checkpoint samples.
        assertNull(db.sessions().session(id))
        assertTrue(db.imports().activities().isEmpty())
    }

    @Test fun destroyedServiceIgnoresQueuedSidecarCompletionWithoutRebroadcastingRecorderState() {
        command { RecordingServiceController.start(app, id) }
        advance(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        startupWriter.execute { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
        assertTrue(entered.await(20, TimeUnit.SECONDS))
        var beforeRow: com.example.shanji.dev.data.ActiveSessionRow? = null
        var beforeBytes: ByteArray? = null
        var broadcastsBefore = -1
        var ackBefore = -1
        fun recorderBroadcasts() = shadowOf(app).broadcastIntents.count {
            it.action == RecordingServiceState.ACTION_STATE_CHANGED
        }
        try {
            listener().onLocationChanged(fix())
            writer.submit {}.get(20, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle() // Settle queues sidecar append behind the blocked task.
            assertEquals(1L, row().durablePointCount)
            assertEquals(1, snapshot().pendingCount)
            assertEquals(0, snapshot().ackCount)
            assertTrue(retained.isEmpty())
            beforeRow = row()
            beforeBytes = journal()
            broadcastsBefore = recorderBroadcasts()
            ackBefore = snapshot().ackCount
            service.onDestroy()
            destroyed = true
        } finally { release.countDown() }
        // Shutdown executors are awaited directly; no new drain barriers are submitted.
        assertTrue(writer.awaitTermination(20, TimeUnit.SECONDS))
        assertTrue(startupWriter.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(broadcastsBefore, recorderBroadcasts())
        assertEquals(ackBefore, snapshot().ackCount)
        assertTrue(snapshot().closed)
        assertTrue(retained.isEmpty())
        assertEquals(checkNotNull(beforeRow), row())
        assertArrayEquals(checkNotNull(beforeBytes), journal())
        assertTrue(db.imports().activities().isEmpty())
    }
}

