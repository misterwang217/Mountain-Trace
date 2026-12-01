package com.example.shanji.dev.ui

import android.app.Application
import android.content.*
import android.os.Handler
import android.os.Looper
import android.os.Message
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.recording.*
import java.io.File
import java.io.RandomAccessFile
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
class RecordRecoveryLifecycleTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var context: CommandContext
    private lateinit var db: ImportDatabase
    private lateinit var databaseFile: File
    private lateinit var root: File
    private lateinit var sessions: ActiveSessionRepository
    private lateinit var model: RecordViewModel
    private lateinit var executor: ExecutorService
    private lateinit var oldActivity: SavedActivity
    private lateinit var tracks: PrivateTrackFiles
    private lateinit var oldBytes: ByteArray
    private lateinit var dirtyBytes: ByteArray
    private var backup: File? = null
    private val id = "00000000-0000-0000-0000-000000000001"
    private val store = ViewModelStore()
    private val journal get() = File(root, "sessions/$id/track.journal")
    private fun openDb() = Room.databaseBuilder(app, ImportDatabase::class.java, databaseFile.absolutePath)
        .allowMainThreadQueries().build()
    private fun proof() = WriterQuiescenceProof(id, db.sessions().session(id)!!.revision)
    private fun inspect() = sessions.inspectRecovery(id, proof())
    private fun sample(sequence: Long) = RecordedSample(id, sequence, 0, 30.0, 120.0,
        1_790_000_000_000 + sequence * 1000, sequence * 1_000_000_000,
        "gps", null, 100.0, null, 1_790_000_000_050 + sequence * 1000)

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        context = CommandContext(app)
        root = temp.newFolder("private")
        databaseFile = File(temp.root, "recv.db")
        db = openDb()
        tracks = PrivateTrackFiles(root, syncDirectory = {})
        oldBytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("single_point.gpx")).use { it.readBytes() }
        val imports = GpxRepository(db, tracks)
        imports.importGpx(UUID.randomUUID().toString(), { oldBytes.inputStream() }, "old.gpx", CoordinateSystem.WGS84)
        oldActivity = imports.history().single()
        sessions = ActiveSessionRepository(db, root, syncDirectory = {})
        val recording = sessions.beginRecording(id, sessions.start(id).revision)
        assertEquals(SampleDecisionStatus.ACCEPTED,
            sessions.appendCheckpoint(id, recording.revision, sample(1), SampleQualityPolicy()).status)
        SessionJournal(root, id, createIfMissing = false).append(sample(2), SampleQualityPolicy())
        RandomAccessFile(journal, "rw").use { it.setLength(it.length() - 1) }
        dirtyBytes = journal.readBytes()
        assertEquals(RecoveryInspectionStatus.TAIL_REPAIRABLE, inspect().status)
        model = RecordViewModel(app)
        RecordViewModel::class.java.getDeclaredField("activeSessionRepository").apply { isAccessible = true }.set(model, sessions)
        executor = RecordViewModel::class.java.getDeclaredField("sketchExecutor").apply { isAccessible = true }.get(model) as ExecutorService
        store.put("record", model)
        model.observeWhileVisible(context)
        postState()
        drain()
        assertEquals(SavedTrackSketchStatus.UNAVAILABLE, model.state.savedTrackSketch!!.status)
        assertEquals(1L, model.state.checkpoint!!.durableSequence)
    }

    @After fun teardown() {
        store.clear()
        assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
        idle()
        db.close()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun drain() { idle(); executor.submit {}.get(20, TimeUnit.SECONDS); idle() }
    private fun receiver(action: String) = context.receivers.entries.single { it.value.hasAction(action) }.key
    private fun postState() {
        val row = db.sessions().session(id)!!
        receiver(RecordingServiceState.ACTION_STATE_CHANGED).onReceive(context,
            RecordingServiceState(id, RecordingStatus.RECOVERY_REQUIRED,
                durableSequence = row.durableSequence, durablePointCount = row.durablePointCount,
                segmentIndex = row.currentSegmentNo).toBroadcastIntent(context))
    }
    private fun postReceipt(request: String, inspection: RecoveryInspection,
        target: BroadcastReceiver = receiver(RecoveryInspectionBroadcast.ACTION_RESULT)) {
        target.onReceive(context, RecoveryInspectionBroadcast.toIntent(context, request, inspection))
    }
    private fun checkRequest(): String {
        model.checkRecovery(context)
        assertTrue(model.state.recoveryCheckPending)
        return checkNotNull(RecordingServiceController.requestedRecoveryRequestId(context.commands.last()))
    }
    private fun beginRepair(): String {
        postReceipt(checkRequest(), inspect())
        idle()
        assertTrue(canRepairRecoveredTail(model.state))
        val before = context.commands.size
        model.repairRecovered(context)
        model.repairRecovered(context) // Pending confirmation cannot queue another repair.
        assertEquals(before + 1, context.commands.size)
        assertTrue(model.state.recoveryCheckPending)
        return checkNotNull(RecordingServiceController.requestedRecoveryRequestId(context.commands.last()))
    }
    private fun repairFiles(): RecoveryInspection {
        val inspected = inspect()
        val result = sessions.repairInspectedSession(RepairSessionRequest(id,
            checkNotNull(inspected.inspectedRevision), checkNotNull(inspected.journalSizeBytes),
            checkNotNull(inspected.journalSha256)), proof())
        backup = File(root, checkNotNull(result.repair!!.preservedRelativePath))
        assertArrayEquals(dirtyBytes, backup!!.readBytes())
        return inspect().also { assertEquals(RecoveryInspectionStatus.READY, it.status) }
    }
    private fun assertAvailable() {
        assertFalse(model.state.recoveryCheckPending)
        assertEquals(RecordPhase.RECOVERY_REQUIRED, model.state.phase)
        val sketch = checkNotNull(model.state.savedTrackSketch)
        assertEquals(SavedTrackSketchStatus.AVAILABLE, sketch.status)
        assertEquals(1L, sketch.durableSequence)
        assertEquals(1L, sketch.savedPointCount)
        assertEquals(1, sketch.outline!!.sourcePointCount)
        assertTrue(model.state.recoveryRequestMessage.orEmpty().contains("已修复"))
    }
    private fun assertPreserved() {
        val row = db.sessions().session(id)!!
        val currentJournal = journal.readBytes()
        assertEquals(listOf(oldActivity), GpxRepository(db, tracks).history())
        db.close()
        db = openDb()
        assertEquals(row, db.sessions().session(id))
        assertEquals(listOf(oldActivity), GpxRepository(db, tracks).history())
        assertArrayEquals(oldBytes, checkNotNull(tracks.storedFile(oldActivity.asset)).readBytes())
        assertArrayEquals(currentJournal, journal.readBytes())
        backup?.let { assertArrayEquals(dirtyBytes, it.readBytes()) }
    }

    @Test fun repairedCheckpointReload() {
        val request = beginRepair()
        val ready = repairFiles()
        postState() // The service publishes the unchanged checkpoint before its repair receipt.
        postReceipt(request, ready)
        drain()
        assertAvailable()
        assertPreserved()
    }

    @Test fun wrongRepairIdentity() {
        val request = beginRepair()
        val ready = repairFiles()
        postState()
        postReceipt(UUID.randomUUID().toString(), ready)
        postReceipt(request, ready.copy(sessionId = "00000000-0000-0000-0000-000000000002"))
        drain()
        assertTrue(model.state.recoveryCheckPending)
        assertEquals(SavedTrackSketchStatus.UNAVAILABLE, model.state.savedTrackSketch!!.status)
        postReceipt(request, ready)
        drain()
        assertAvailable()
        assertPreserved()
    }

    @Test fun failedRepairKeepsSketch() {
        val request = beginRepair()
        val before = model.state.savedTrackSketch
        postReceipt(request, inspect().copy(status = RecoveryInspectionStatus.CHANGED, allowedActions = emptySet()))
        drain()
        assertFalse(model.state.recoveryCheckPending)
        assertNull(model.state.recoveryInspection)
        assertTrue(model.state.recoveryRequestMessage.orEmpty().contains("未确认"))
        assertSame(before, model.state.savedTrackSketch)
        repeat(3) { postState(); drain() }
        assertSame(before, model.state.savedTrackSketch)
        assertArrayEquals(dirtyBytes, journal.readBytes())
        assertPreserved()
    }

    @Test fun repeatedReceiptKeepsSketch() {
        val request = beginRepair()
        val ready = repairFiles()
        postState()
        postReceipt(request, ready)
        drain()
        assertAvailable()
        val before = model.state.savedTrackSketch
        repeat(3) { postReceipt(request, ready); postState(); drain() }
        assertSame(before, model.state.savedTrackSketch)
        postReceipt(checkRequest(), ready)
        drain()
        assertSame(before, model.state.savedTrackSketch)
        assertPreserved()
    }

    @Test fun timeoutThenNewCheck() {
        val old = checkRequest()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        assertFalse(model.state.recoveryCheckPending)
        assertTrue(model.state.recoveryRequestMessage.orEmpty().contains("暂未收到"))
        postReceipt(old, inspect())
        idle()
        assertNull(model.state.recoveryInspection)
        val fresh = checkRequest()
        assertNotEquals(old, fresh)
        postReceipt(old, inspect())
        idle()
        assertTrue(model.state.recoveryCheckPending)
        postReceipt(fresh, inspect())
        idle()
        assertFalse(model.state.recoveryCheckPending)
        assertEquals(RecoveryInspectionStatus.TAIL_REPAIRABLE, model.state.recoveryInspection!!.status)
        assertPreserved()
    }

    @Test fun slowRepairFreshCheck() {
        val request = beginRepair()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        assertFalse(model.state.recoveryCheckPending)
        val ready = repairFiles()
        postState()
        postReceipt(request, ready)
        drain()
        assertNull(model.state.recoveryInspection)
        assertEquals(SavedTrackSketchStatus.UNAVAILABLE, model.state.savedTrackSketch!!.status)
        val fresh = checkRequest()
        postReceipt(fresh, ready)
        drain()
        assertEquals(ready, model.state.recoveryInspection)
        assertFalse(model.state.recoveryCheckPending)
        assertEquals(RecordPhase.RECOVERY_REQUIRED, model.state.phase)
        assertEquals(SavedTrackSketchStatus.AVAILABLE, model.state.savedTrackSketch!!.status)
        assertEquals(1L, model.state.savedTrackSketch!!.durableSequence)
        assertEquals(1L, model.state.savedTrackSketch!!.savedPointCount)
        assertPreserved()
    }

    @Test fun invalidFreshCheck() {
        val ready = repairFiles()
        val before = model.state.savedTrackSketch
        listOf(
            ready.copy(confirmedPrefixMatches = false),
            ready.copy(journalFormatVersion = null),
            ready.copy(validEntryCount = null),
            ready.copy(observedLastSequence = null),
            ready.copy(unconfirmedEntryCount = 1),
            ready.copy(status = RecoveryInspectionStatus.CHANGED, allowedActions = emptySet()),
        ).forEach { invalid ->
            postReceipt(checkRequest(), invalid)
            drain()
            assertFalse(model.state.recoveryCheckPending)
            assertSame(before, model.state.savedTrackSketch)
            postState()
            drain()
            assertSame(before, model.state.savedTrackSketch)
        }
        assertPreserved()
    }

    private fun newWindowWithSuspendedPost(beforeFreshRead: () -> Unit): SuspendedPostHandler {
        store.clear()
        assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
        idle()
        var attempts = 0
        model = RecordViewModel(app) { key ->
            if (++attempts > 1) beforeFreshRead()
            sessions.readConfirmedProgressSnapshot(key.sessionId, key.durableSequence, key.savedPointCount)
        }
        RecordViewModel::class.java.getDeclaredField("activeSessionRepository").apply { isAccessible = true }.set(model, sessions)
        executor = RecordViewModel::class.java.getDeclaredField("sketchExecutor").apply { isAccessible = true }.get(model) as ExecutorService
        val handler = SuspendedPostHandler()
        RecordViewModel::class.java.getDeclaredField("mainHandler").apply { isAccessible = true }.set(model, handler)
        store.put("record", model)
        model.observeWhileVisible(context)
        postState()
        idle()
        assertTrue(handler.entered.await(20, TimeUnit.SECONDS))
        assertEquals(SavedTrackSketchStatus.LOADING, model.state.savedTrackSketch!!.status)
        return handler
    }

    @Test fun oldReadDuringRepair() = suspendedReadRepair(clear = false)
    @Test fun readDuringRepairClear() = suspendedReadRepair(clear = true)

    private fun suspendedReadRepair(clear: Boolean) {
        val betweenEntered = CountDownLatch(1)
        val betweenRelease = CountDownLatch(1)
        val handler = newWindowWithSuspendedPost {
            betweenEntered.countDown(); check(betweenRelease.await(20, TimeUnit.SECONDS))
        }
        try {
            // Old read has produced its real dirty-tail result but is paused before Handler enqueue.
            val request = beginRepair()
            val ready = repairFiles()
            postState()
            postReceipt(request, ready)
            idle()
            assertEquals(ready, model.state.recoveryInspection)
            assertEquals(SavedTrackSketchStatus.LOADING, model.state.savedTrackSketch!!.status)
            val latest = model.state.savedTrackSketch
            postState() // Deduplicated same-key notification must not invalidate the queued fresh read.
            idle()
            assertSame(latest, model.state.savedTrackSketch)
            if (clear) store.clear()
            val expected = model.state
            handler.release.countDown()
            if (clear) assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            else assertTrue(betweenEntered.await(20, TimeUnit.SECONDS))
            idle() // Old post runs while the fresh file read itself is suspended, independent of executor task order.
            if (clear) assertEquals(expected, model.state) else {
                assertSame(latest, model.state.savedTrackSketch)
                assertEquals(SavedTrackSketchStatus.LOADING, model.state.savedTrackSketch!!.status)
            }
        } finally {
            handler.release.countDown()
            betweenRelease.countDown()
        }
        if (clear) {
            val dead = model.state
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            idle()
            assertEquals(dead, model.state)
        } else {
            drain()
            assertAvailable()
        }
        assertPreserved()
    }

    // Fixture-only suspension models a background thread descheduled just before posting its result.
    private class SuspendedPostHandler : Handler(Looper.getMainLooper()) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val firstBackgroundPost = AtomicBoolean(true)
        override fun sendMessageAtTime(message: Message, uptimeMillis: Long): Boolean {
            if (Thread.currentThread() !== Looper.getMainLooper().thread && firstBackgroundPost.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(20, TimeUnit.SECONDS))
            }
            return super.sendMessageAtTime(message, uptimeMillis)
        }
    }

    @Test fun stoppedAndClearedReceipts() {
        val oldReceiver = receiver(RecoveryInspectionBroadcast.ACTION_RESULT)
        val old = checkRequest()
        postReceipt(old, inspect(), oldReceiver)
        model.stopObserving()
        model.observeWhileVisible(context)
        val fresh = checkRequest()
        idle()
        assertTrue(model.state.recoveryCheckPending)
        assertNull(model.state.recoveryInspection)
        postReceipt(fresh, inspect())
        idle()
        assertNotNull(model.state.recoveryInspection)
        val pending = checkRequest()
        postReceipt(pending, inspect())
        store.clear()
        val dead = model.state
        val commands = context.commands.size
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        assertEquals(dead, model.state)
        assertEquals(commands, context.commands.size)
        assertTrue(context.receivers.isEmpty())
        assertPreserved()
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
