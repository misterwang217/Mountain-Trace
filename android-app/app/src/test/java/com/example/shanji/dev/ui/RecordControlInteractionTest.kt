package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

/** Exercises the dispatch function used by the actual Compose controls with changing presentations.
 * The repository has no Compose touch-test dependency; these are semantic interaction checks,
 * not physical coordinate or layout-size acceptance.
 */
class RecordControlInteractionTest {
    @Test fun repeatedContinueAfterStateUpdateCannotPauseAndExplicitPauseStillWorks() {
        var state = RecordUiState(phase = RecordPhase.PAUSED, activeSessionId = "test-session",
            controllerAvailable = true, locationAccess = LocationAccess.PRECISE)
        val received = mutableListOf<RecordAction>()
        val dispatch: (RecordAction) -> Unit = { operation ->
            received += operation
            state = state.copy(phase = when (operation) {
                RecordAction.RESUME -> RecordPhase.RECORDING
                RecordAction.PAUSE -> RecordPhase.PAUSED
                else -> error("Unexpected operation")
            })
        }
        fun touchContinue() = dispatchNormalRecordControl(RecordAction.RESUME, presentRecordState(state).actions, dispatch)
        fun touchPause() = dispatchNormalRecordControl(RecordAction.PAUSE, presentRecordState(state).actions, dispatch)

        touchPause() // The left control is unavailable while paused.
        assertTrue(received.isEmpty())
        touchContinue()
        assertEquals(RecordPhase.RECORDING, state.phase)
        touchContinue() // The same right-side operation after the service snapshot changes.
        assertEquals(listOf(RecordAction.RESUME), received)
        assertEquals(RecordPhase.RECORDING, state.phase)
        touchPause() // Deliberate pause still works from its own left-side operation.
        assertEquals(RecordPhase.PAUSED, state.phase)
        touchContinue()
        assertEquals(listOf(RecordAction.RESUME, RecordAction.PAUSE, RecordAction.RESUME), received)
    }

    @Test fun normalControlDoesNotDispatchUnavailableCommandsOrReplaceExistingFinishFlow() {
        val received = mutableListOf<RecordAction>()
        for (phase in listOf(RecordPhase.IDLE, RecordPhase.WAITING_FOR_FIRST_FIX, RecordPhase.RECOVERY_REQUIRED)) {
            val state = RecordUiState(phase = phase, controllerAvailable = true)
            val actions = presentRecordState(state).actions
            dispatchNormalRecordControl(RecordAction.RESUME, actions, received::add)
            dispatchNormalRecordControl(RecordAction.PAUSE, actions, received::add)
            dispatchNormalRecordControl(RecordAction.FINISH, actions, received::add)
        }
        assertTrue(received.isEmpty())
        val pending = mutableListOf<RecordAction>()
        handleAction(RecordAction.FINISH, received::add, pending::add)
        assertEquals(listOf(RecordAction.FINISH), pending)
        assertTrue(received.isEmpty()) // Existing finish confirmation remains separate.
    }
}
