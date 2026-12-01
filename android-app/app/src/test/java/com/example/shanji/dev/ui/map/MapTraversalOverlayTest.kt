package com.example.shanji.dev.ui.map

import org.junit.Assert.*
import org.junit.Test

class MapTraversalOverlayTest {
    @Test fun overlayDoesNotReschedulePendingCameraOrConsumeIt() {
        val decision = mapCameraRenderDecision(false, false, false, true, true, 9L, 8L, 7L)
        assertEquals(MapCameraIntent.NONE, decision.intent)
        assertFalse(decision.invalidate)
        assertEquals(7L, decision.consumedId)
    }
    @Test fun overlayDoesNotSuppressRealConcurrentCameraRequest() {
        val decision = mapCameraRenderDecision(false, false, true, true, true, 9L, 8L, 7L)
        assertEquals(MapCameraIntent.ROUTE, decision.intent)
        assertTrue(decision.invalidate)
    }
}
