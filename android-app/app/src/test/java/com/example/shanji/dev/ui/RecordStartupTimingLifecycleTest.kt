package com.example.shanji.dev.ui

import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.example.shanji.dev.recording.RecordingServiceState
import com.example.shanji.dev.recording.RecordingStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class RecordStartupTimingLifecycleTest {
    private fun state() = RecordingServiceState("s", RecordingStatus.RECORDING,
        startupObservationState = "OBSERVING", startupRetentionStatus = "ACKNOWLEDGED_PREFIX",
        startupObservationCount = 1, startupAckCount = 1, startupWindowSessionId = "s",
        startupRegistrationEpoch = 7, currentRegistrationEpoch = 7, startupSegmentIndex = 0,
        startupFirstObservationOrdinal = 0, startupFirstReceivedElapsedNanos = 10,
        startupFirstAckElapsedNanos = 20, startupStatePublishedElapsedNanos = 30)
    private fun receive(model: RecordViewModel, state: RecordingServiceState) {
        RecordViewModel::class.java.getDeclaredMethod("receive", RecordingServiceState::class.java)
            .apply { isAccessible = true }.invoke(model, state)
    }
    @Test fun modelCapturesItsOwnReceiptAndClearsTimingForAnUnscopedState() {
        val app = RuntimeEnvironment.getApplication()
        val model = RecordViewModel(app, null, stateReceiptClock = { 40L })
        val store = ViewModelStore(); store.put("model", model)
        try {
            receive(model, state())
            assertEquals(40L, model.state.startupTiming!!.stateReceivedByModelElapsedNanos)
            assertEquals("s", model.state.activeSessionId)
            receive(model, RecordingServiceState("s", RecordingStatus.PAUSED))
            assertNull(model.state.startupTiming)
            assertEquals(RecordPhase.PAUSED, model.state.phase)
        } finally { store.clear() }
    }
    @Test fun aFailedDiagnosticClockCannotBlockNormalRecordStateDelivery() {
        val app = RuntimeEnvironment.getApplication()
        val model = RecordViewModel(app, null, stateReceiptClock = { error("clock unavailable") })
        val store = ViewModelStore(); store.put("model", model)
        try {
            receive(model, state())
            assertEquals(RecordPhase.RECORDING, model.state.phase)
            assertEquals("s", model.state.activeSessionId)
            assertEquals(20L, model.state.startupTiming!!.syncedElapsedNanos)
            assertNull(model.state.startupTiming!!.stateReceivedByModelElapsedNanos)
        } finally { store.clear() }
    }
}