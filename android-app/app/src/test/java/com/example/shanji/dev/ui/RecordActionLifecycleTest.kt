package com.example.shanji.dev.ui

import android.Manifest
import android.app.Application
import android.content.*
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.recording.*
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordActionLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var context: CommandContext
    private lateinit var db: ImportDatabase
    private lateinit var databaseFile: File
    private lateinit var root: File
    private lateinit var tracks: PrivateTrackFiles
    private lateinit var sessions: ActiveSessionRepository
    private lateinit var old: SavedActivity
    private lateinit var oldBytes: ByteArray
    private lateinit var model: RecordViewModel
    private lateinit var executor: ExecutorService
    private val store = ViewModelStore()
    private val id = "00000000-0000-0000-0000-000000000001"
    private val clock = Clock.fixed(Instant.parse("2026-10-03T00:00:00Z"), ZoneOffset.UTC)
    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()
    private fun proof() = WriterQuiescenceProof(id, db.sessions().session(id)!!.revision)
    private fun inspect() = sessions.inspectRecovery(id, proof())
    private fun finalizer(boundary: (FinalizationBoundary) -> Unit = {}) =
        RecordedSessionFinalizer(db, root, clock, ZoneOffset.UTC, syncDirectory = {}, boundary = boundary)
    private fun sample(sequence: Long, segment: Int = 0) = RecordedSample(id, sequence, segment,
        30.0, 120.0 + sequence / 10_000.0, 1_790_000_000_000 + sequence * 1000,
        if (segment == 0) sequence * 1_000_000_000 else 100,
        "gps", 5.0, 100.0 + sequence, null, 1_790_000_000_050 + sequence * 1000)

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        context = CommandContext(app)
        root = temp.newFolder("private")
        databaseFile = File(temp.root, "acts.db")
        db = openDb()
        tracks = PrivateTrackFiles(root, syncDirectory = {})
        sessions = ActiveSessionRepository(db, root, clock, syncDirectory = {})
        oldBytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("single_point.gpx")).use { it.readBytes() }
        val repository = GpxRepository(db, tracks, clock, ZoneOffset.UTC)
        repository.importGpx(UUID.randomUUID().toString(), { oldBytes.inputStream() }, "old.gpx", CoordinateSystem.WGS84)
        old = repository.history().single()
        model = RecordViewModel(app)
        RecordViewModel::class.java.getDeclaredField("activeSessionRepository").apply { isAccessible = true }.set(model, sessions)
        executor = RecordViewModel::class.java.getDeclaredField("sketchExecutor").apply { isAccessible = true }.get(model) as ExecutorService
        store.put("record", model)
    }

    @After fun teardown() {
        store.clear()
        assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
        idle()
        db.close()
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun drain() { idle(); executor.submit {}.get(20, TimeUnit.SECONDS); idle() }
    private fun seed(points: Int = 2) {
        var row = sessions.beginRecording(id, sessions.start(id).revision)
        for (sequence in 1L..points.toLong()) {
            assertEquals(SampleDecisionStatus.ACCEPTED,
                sessions.appendCheckpoint(id, row.revision, sample(sequence), SampleQualityPolicy()).status)
            row = db.sessions().session(id)!!
        }
        sessions.pause(id, row.revision)
    }
    private fun receiver(action: String) = context.receivers.entries.single { it.value.hasAction(action) }.key
    private fun postState(status: RecordingStatus) {
        val row = db.sessions().session(id)!!
        receiver(RecordingServiceState.ACTION_STATE_CHANGED).onReceive(context,
            RecordingServiceState(id, status, durableSequence = row.durableSequence,
                durablePointCount = row.durablePointCount, segmentIndex = row.currentSegmentNo).toBroadcastIntent(context))
    }
    private fun postReceipt(request: String, receipt: RecoveryInspection) {
        receiver(RecoveryInspectionBroadcast.ACTION_RESULT).onReceive(context,
            RecoveryInspectionBroadcast.toIntent(context, request, receipt))
    }
    private fun checkRequest(): String {
        model.checkRecovery(context)
        assertTrue(model.state.recoveryCheckPending)
        return checkNotNull(RecordingServiceController.requestedRecoveryRequestId(context.commands.last()))
    }
    private fun prepareInspection(expected: RecoveryInspectionStatus): RecoveryInspection {
        model.observeWhileVisible(context)
        postState(RecordingStatus.RECOVERY_REQUIRED)
        drain()
        val receipt = inspect()
        assertEquals(expected, receipt.status)
        postReceipt(checkRequest(), receipt)
        idle()
        assertEquals(receipt, model.state.recoveryInspection)
        return receipt
    }
    private fun confirmedFinish(receipt: RecoveryInspection): String {
        val before = context.commands.size
        model.finishRecovered(context)
        model.finishRecovered(context)
        assertEquals(before + 1, context.commands.size)
        val request = assertCommand(RecordingServiceController.actionFinishRecovered(), receipt)
        assertTrue(model.state.recoveryCheckPending)
        assertNull(model.state.recoveryInspection)
        return request.requestId
    }
    private fun assertCommand(action: String, receipt: RecoveryInspection): RecoveredActionRequest {
        val command = context.commands.last()
        assertEquals(action, command.action)
        assertEquals(id, RecordingServiceController.requestedSessionId(command))
        val request = checkNotNull(RecordingServiceController.requestedRecoveredAction(command))
        assertEquals(receipt.inspectedRevision, request.expectedRevision)
        assertEquals(receipt.journalSizeBytes, request.expectedJournalSizeBytes)
        assertEquals(receipt.journalSha256, request.expectedJournalSha256)
        return request
    }
    private fun completeAndNotify(receipt: RecoveryInspection) {
        val completed = finalizer().complete(id, checkNotNull(receipt.inspectedRevision))
        assertEquals(id, completed.id)
        assertEquals("completed", db.sessions().session(id)!!.state)
        postState(RecordingStatus.COMPLETED)
        drain()
        assertEquals(RecordPhase.COMPLETED, model.state.phase)
        assertFalse(model.state.recoveryCheckPending)
        assertNull(model.state.recoveryInspection)
        val saved = GpxRepository(db, tracks, clock, ZoneOffset.UTC).history().single { it.activity.id == id }
        assertEquals(2, saved.summary.pointCount)
        assertEquals(2, (GpxRepository(db, tracks).loadTrack(saved) as SavedTrackLoadResult.Loaded).track.pointCount)
        assertEquals(completed, finalizer().complete(id, checkNotNull(receipt.inspectedRevision)))
        assertEquals(2, db.imports().activities().size)
    }
    private fun assertReopened() {
        val expected = GpxRepository(db, tracks, clock, ZoneOffset.UTC).history()
        val allBytes = expected.associate { it.asset.id to checkNotNull(tracks.storedFile(it.asset)).readBytes() }
        val row = db.sessions().session(id)!!
        val journal = File(root, row.journalRelativePath).readBytes()
        assertEquals(old, expected.single { it.activity.id == old.activity.id })
        db.close()
        db = openDb()
        assertEquals(row, db.sessions().session(id))
        assertEquals(expected, GpxRepository(db, tracks, clock, ZoneOffset.UTC).history())
        expected.forEach { assertArrayEquals(allBytes.getValue(it.asset.id), checkNotNull(tracks.storedFile(it.asset)).readBytes()) }
        assertArrayEquals(oldBytes, checkNotNull(tracks.storedFile(old.asset)).readBytes())
        assertArrayEquals(journal, File(root, row.journalRelativePath).readBytes())
    }

    @Test fun readyFinishOnce() {
        seed()
        val receipt = prepareInspection(RecoveryInspectionStatus.READY)
        val request = confirmedFinish(receipt)
        completeAndNotify(receipt)
        val completed = model.state
        postReceipt(request, receipt)
        idle()
        assertEquals(completed, model.state)
        assertReopened()
    }

    @Test fun finalizationRetryOnce() {
        seed()
        val row = db.sessions().session(id)!!
        assertThrows(IllegalStateException::class.java) {
            finalizer { if (it == FinalizationBoundary.FINALIZING_SAVED) throw IllegalStateException("fixture interruption") }
                .complete(id, row.revision)
        }
        assertEquals("finalizing", db.sessions().session(id)!!.state)
        assertEquals(1, db.imports().activities().size)
        val receipt = prepareInspection(RecoveryInspectionStatus.FINALIZATION_PENDING)
        val before = context.commands.size
        model.resumeRecovered(context)
        assertEquals(before, context.commands.size)
        confirmedFinish(receipt)
        completeAndNotify(receipt)
        assertReopened()
    }

    @Test fun deniedResumeThenFinish() {
        seed()
        val receipt = prepareInspection(RecoveryInspectionStatus.READY)
        val phase = model.state.phase
        val checkpoint = model.state.checkpoint
        val before = context.commands.size
        model.resumeRecovered(context)
        assertEquals(before, context.commands.size)
        assertEquals(phase, model.state.phase)
        assertEquals(checkpoint, model.state.checkpoint)
        assertEquals(receipt, model.state.recoveryInspection)
        assertFalse(model.state.recoveryCheckPending)
        assertEquals(LocationAccess.NOT_GRANTED, model.state.locationAccess)
        assertEquals(RecordAction.REQUEST_LOCATION_PERMISSION, model.state.recoveryRequestAction)
        confirmedFinish(receipt)
        completeAndNotify(receipt)
        assertReopened()
    }

    @Test fun resumedNewSegment() {
        seed()
        val receipt = prepareInspection(RecoveryInspectionStatus.READY)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        model.refreshAccess(LocationAccess.PRECISE, NotificationAccess.GRANTED)
        val before = context.commands.size
        model.resumeRecovered(context)
        model.resumeRecovered(context)
        assertEquals(before + 1, context.commands.size)
        assertCommand(RecordingServiceController.actionResumeRecovered(), receipt)
        assertTrue(model.state.recoveryCheckPending)
        val recovered = sessions.recover(id)
        assertEquals(RecoveryInspectionStatus.READY, inspect().status)
        val resumed = sessions.resume(id, recovered.session.revision)
        assertEquals(1, resumed.currentSegmentNo)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            sessions.appendCheckpoint(id, resumed.revision, sample(3, 1), SampleQualityPolicy()).status)
        postState(RecordingStatus.RECORDING)
        drain()
        assertEquals(RecordPhase.RECORDING, model.state.phase)
        assertFalse(model.state.recoveryCheckPending)
        assertEquals(3L, model.state.checkpoint!!.savedPointCount)
        assertEquals(1, model.state.checkpoint!!.segmentIndex)
        assertEquals(SavedTrackSketchStatus.AVAILABLE, model.state.savedTrackSketch!!.status)
        assertEquals(2, model.state.savedTrackSketch!!.segmentCount)
        assertEquals(1, db.imports().activities().size)
        assertReopened()
    }

    @Test fun zeroAbandonOnce() {
        seed(points = 0)
        val receipt = prepareInspection(RecoveryInspectionStatus.ZERO_POINT)
        val row = db.sessions().session(id)!!
        val journal = File(root, row.journalRelativePath).readBytes()
        val before = context.commands.size
        model.abandonEmptyRecovered(context)
        model.abandonEmptyRecovered(context)
        assertEquals(before + 1, context.commands.size)
        assertCommand(RecordingServiceController.actionAbandonEmptyRecovered(), receipt)
        val abandoned = sessions.abandonEmptySession(AbandonEmptySessionRequest(id,
            checkNotNull(receipt.inspectedRevision), checkNotNull(receipt.journalSizeBytes),
            checkNotNull(receipt.journalSha256)), proof())
        assertEquals("abandoned_empty", abandoned.state)
        assertNull(abandoned.activeSlot)
        postState(RecordingStatus.EMPTY_STOPPED)
        drain()
        assertEquals(RecordPhase.EMPTY_STOPPED, model.state.phase)
        assertTrue(model.state.emptyRecordAbandoned)
        assertFalse(model.state.recoveryCheckPending)
        assertFalse(model.state.hasRecoverableSession)
        assertEquals(1, db.imports().activities().size)
        assertArrayEquals(journal, File(root, row.journalRelativePath).readBytes())
        assertReopened()
    }

    @Test fun finishTimeoutNewCheck() {
        seed()
        val receipt = prepareInspection(RecoveryInspectionStatus.READY)
        val oldRequest = confirmedFinish(receipt)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        assertFalse(model.state.recoveryCheckPending)
        assertEquals(RecordPhase.RECOVERY_REQUIRED, model.state.phase)
        assertTrue(model.state.recoveryRequestMessage.orEmpty().contains("暂未收到"))
        assertEquals(1, db.imports().activities().size)
        val newRequest = checkRequest()
        postReceipt(oldRequest, receipt)
        idle()
        assertTrue(model.state.recoveryCheckPending)
        assertNull(model.state.recoveryInspection)
        postReceipt(newRequest, inspect())
        idle()
        assertEquals(receipt, model.state.recoveryInspection)
        confirmedFinish(receipt)
        completeAndNotify(receipt)
        assertReopened()
    }

    private class CommandContext(base: Context) : ContextWrapper(base) {
        val receivers = LinkedHashMap<BroadcastReceiver, IntentFilter>()
        val commands = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun startService(service: Intent): ComponentName? { commands += Intent(service); return service.component }
        override fun startForegroundService(service: Intent): ComponentName? { commands += Intent(service); return service.component }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? =
            super.registerReceiver(receiver, filter).also { if (receiver != null) receivers[receiver] = filter }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? =
            super.registerReceiver(receiver, filter, flags).also { if (receiver != null) receivers[receiver] = filter }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?, scheduler: Handler?): Intent? =
            super.registerReceiver(receiver, filter, permission, scheduler).also { if (receiver != null) receivers[receiver] = filter }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?, scheduler: Handler?, flags: Int): Intent? =
            super.registerReceiver(receiver, filter, permission, scheduler, flags).also { if (receiver != null) receivers[receiver] = filter }
        override fun unregisterReceiver(receiver: BroadcastReceiver) { super.unregisterReceiver(receiver); receivers.remove(receiver) }
    }
}
