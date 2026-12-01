package com.example.shanji.dev.recording

import org.junit.Assert.*
import org.junit.Test

class RecordingQualityLogSelectionTest {
    @Test fun denseRejectedCallbacksAreBoundedButEveryAcceptedPointGetsAnOffer() {
        val selection = RecordingQualityLogSelection()
        var rejected = 0
        var accepted = 0
        repeat(900) { index ->
            val time = index * 200_000_000L
            if (selection.shouldLog("session",1,time,false)) rejected++
            if (index % 50 == 0 && selection.shouldLog("session",1,time,true)) accepted++
        }
        assertEquals(36,rejected)
        assertEquals(18,accepted)
    }
    @Test fun boundaryIsFiveSecondsAndAcceptedPointsDoNotConsumeRejectedWindows() {
        val selection = RecordingQualityLogSelection()
        assertTrue(selection.shouldLog("session",1,0,false))
        assertTrue(selection.shouldLog("session",1,1,true))
        assertTrue(selection.shouldLog("session",1,2,true))
        assertFalse(selection.shouldLog("session",1,4_999_999_999,false))
        assertTrue(selection.shouldLog("session",1,5_000_000_000,false))
    }
    @Test fun newRegistrationOrSessionStartsANewRejectedWindow() {
        val selection = RecordingQualityLogSelection()
        assertTrue(selection.shouldLog("first",1,100,false))
        assertTrue(selection.shouldLog("first",2,101,false))
        assertTrue(selection.shouldLog("second",2,102,false))
        assertFalse(selection.shouldLog("second",2,103,false))
    }
    @Test fun olderOrNegativeReceiptCannotPoisonTheNextWindow() {
        val selection = RecordingQualityLogSelection()
        assertFalse(selection.shouldLog("session",1,-1,true))
        assertFalse(selection.shouldLog("session",1,-1,false))
        assertTrue(selection.shouldLog("session",1,100,false))
        assertFalse(selection.shouldLog("session",1,99,false))
        assertTrue(selection.shouldLog("session",1,5_000_000_100,false))
    }
    @Test fun changedRejectionReasonIsRetainedWithinTheSameWindow() {
        val selection = RecordingQualityLogSelection()
        assertTrue(selection.shouldLog("session",1,0,false,"horizontal_accuracy"))
        assertFalse(selection.shouldLog("session",1,1,false,"horizontal_accuracy"))
        assertTrue(selection.shouldLog("session",1,2,false,"mock_location"))
        assertTrue(selection.shouldLog("session",1,3,false,"location_observation_time"))
        assertFalse(selection.shouldLog("session",1,4,false,"location_observation_time"))
    }
}
