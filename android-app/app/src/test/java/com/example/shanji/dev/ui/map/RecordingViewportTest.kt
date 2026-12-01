package com.example.shanji.dev.ui.map

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingViewportTest {
    @Test fun zoomOutStepsStopAtTheHundredMeterScale() {
        assertEquals(17.5f, recordingZoomAfterEdge(18f, .5f), .001f)
        val capped = recordingZoomAfterEdge(17.5f, .8f)
        assertEquals(17.178f, capped, .001f)
        assertEquals(capped, recordingZoomAfterEdge(capped, 1f), .001f)
        assertEquals(16f, recordingZoomAfterEdge(16f, 2f), .001f)
    }

    @Test fun keepsCameraStillInSafeAreaAndRecentersNearEveryEdge() {
        val margin = 64
        assertFalse(recordingArrowNearEdge(200, 64, 400, 600, margin))
        assertFalse(recordingArrowNearEdge(200, 300, 400, 600, margin))
        for ((x, y) in listOf(200 to 63, 200 to 536, 63 to 300, 336 to 300, 200 to -50)) {
            assertTrue(recordingArrowNearEdge(x, y, 400, 600, margin))
        }
    }

    @Test fun shortViewportStillHasRoomToMoveAfterRecentering() {
        assertFalse(recordingArrowNearEdge(40, 30, 80, 60, 64))
        assertTrue(recordingArrowNearEdge(40, 14, 80, 60, 64))
    }
}
