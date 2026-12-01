package com.example.shanji.dev.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import com.example.shanji.dev.recording.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordLifecycleTest {
    private lateinit var app: Application
    private lateinit var context: CommandContext
    private lateinit var model: RecordViewModel
    private val store = ViewModelStore()
    private val id = "00000000-0000-0000-0000-000000000001"

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        context = CommandContext(app)
        model = RecordViewModel(app)
        store.put("record", model)
        model.observeWhileVisible(context)
        assertEquals(2, context.receivers.size)
    }

    @After fun teardown() {
        store.clear()
        val executor = RecordViewModel::class.java.getDeclaredField("sketchExecutor")
            .apply { isAccessible = true }.get(model) as ExecutorService
        assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun receiver(): BroadcastReceiver = context.receivers.entries.single {
        it.value.hasAction(RecordingServiceState.ACTION_STATE_CHANGED)
    }.key

    // Deliver to the actual registered receiver now, leaving its posted ViewModel work queued.
    private fun postSnapshot(receiver: BroadcastReceiver = receiver(), status: RecordingStatus) {
        receiver.onReceive(context, RecordingServiceState(id, status).toBroadcastIntent(context))
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun recording() {
        postSnapshot(status = RecordingStatus.RECORDING)
        idle()
        assertEquals(id, model.state.activeSessionId)
        assertEquals(RecordPhase.RECORDING, model.state.phase)
    }

    @Test fun stoppedSnapshotIgnored() {
        recording()
        postSnapshot(status = RecordingStatus.COMPLETED)
        model.stopObserving()
        val stopped = model.state
        idle()
        assertEquals(stopped, model.state)
        assertTrue(context.receivers.isEmpty())
    }

    @Test fun clearedSnapshotIgnored() {
        recording()
        postSnapshot(status = RecordingStatus.COMPLETED)
        store.clear()
        val dead = model.state
        idle()
        assertEquals(dead, model.state)
        assertTrue(context.receivers.isEmpty())
    }

    @Test fun oldEpochKeepsNewCheck() {
        recording()
        val oldReceiver = receiver()
        postSnapshot(oldReceiver, RecordingStatus.COMPLETED)
        model.stopObserving()
        model.observeWhileVisible(context)
        model.checkRecovery(context)
        assertTrue(model.state.recoveryCheckPending)
        val waiting = model.state
        idle()
        assertEquals(waiting, model.state)
        assertTrue(model.state.recoveryCheckPending)
    }

    @Test fun newEpochReceivesSnapshot() {
        recording()
        val oldReceiver = receiver()
        model.stopObserving()
        model.observeWhileVisible(context)
        assertNotSame(oldReceiver, receiver())
        postSnapshot(status = RecordingStatus.PAUSED)
        idle()
        assertEquals(RecordPhase.PAUSED, model.state.phase)
        assertEquals(id, model.state.activeSessionId)
        // Even delivery to a previously unregistered receiver cannot enter the new observer epoch.
        postSnapshot(oldReceiver, RecordingStatus.COMPLETED)
        val current = model.state
        idle()
        assertEquals(current, model.state)
    }

    @Test fun closedCallbacksIgnored() {
        recording()
        store.clear()
        val dead = model.state
        model.refreshAccess(LocationAccess.PRECISE, NotificationAccess.GRANTED)
        model.handleServiceRequestResult(RecordingRequestResult.PermissionRequired)
        model.start(context)
        model.resumeRecovered(context)
        model.finishRecovered(context)
        model.abandonEmptyRecovered(context)
        model.repairRecovered(context)
        idle()
        assertEquals(dead, model.state)
    }

    @Test fun closedControlsDoNotQueue() {
        recording()
        store.clear()
        val dead = model.state
        context.commands.clear()
        model.pause(context)
        model.resume(context)
        model.finish(context)
        model.checkRecovery(context)
        assertFalse(model.reconcileLocationAccess(context, fineGranted = false, coarseGranted = false))
        model.observeWhileVisible(context)
        model.stopObserving()
        idle()
        assertTrue(context.commands.isEmpty())
        assertTrue(context.receivers.isEmpty())
        assertEquals(dead, model.state)
    }

    private class CommandContext(base: Context) : ContextWrapper(base) {
        val receivers = LinkedHashMap<BroadcastReceiver, IntentFilter>()
        val commands = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun startService(service: Intent): ComponentName? {
            commands += Intent(service)
            return service.component
        }
        override fun startForegroundService(service: Intent): ComponentName? {
            commands += Intent(service)
            return service.component
        }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? =
            super.registerReceiver(receiver, filter).also { if (receiver != null) receivers[receiver] = filter }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? =
            super.registerReceiver(receiver, filter, flags).also { if (receiver != null) receivers[receiver] = filter }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            broadcastPermission: String?, scheduler: Handler?): Intent? =
            super.registerReceiver(receiver, filter, broadcastPermission, scheduler)
                .also { if (receiver != null) receivers[receiver] = filter }
        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter,
            broadcastPermission: String?, scheduler: Handler?, flags: Int): Intent? =
            super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
                .also { if (receiver != null) receivers[receiver] = filter }
        override fun unregisterReceiver(receiver: BroadcastReceiver) {
            super.unregisterReceiver(receiver)
            receivers.remove(receiver)
        }
    }
}
