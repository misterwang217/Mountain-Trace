package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class ElevationChartPresentationTest {
    @Test fun flatAndSmallFluctuationsHaveReadableMinimumSpanWithoutChangingHeights() {
        val source = listOf(-3.8, 0.0, 3.6)
        val (low, high) = elevationVerticalScale(source)
        assertEquals(20.0, high - low, 1e-9)
        assertTrue(low < source.min() && high > source.max())
        assertEquals(listOf(-3.8, 0.0, 3.6), source)
        assertEquals(-10.0 to 10.0, elevationVerticalScale(listOf(0.0, 0.0)))
        assertEquals(-10.0 to 10.0, elevationVerticalScale(emptyList()))
    }
    @Test fun largeMountainReliefIsNotClippedAndInvalidValuesDoNotPoisonAxis() {
        val (low, high) = elevationVerticalScale(listOf(100.0, 1800.0, Double.NaN))
        assertTrue(low < 100.0 && high > 1800.0)
        assertEquals(1700.0 * 1.16, high - low, 1e-8)
    }
    @Test fun shortRouteDistanceAndSelectionUseMetresWhileLongRoutesUseKilometres() {
        assertEquals("60", elevationDistanceValue(59.5, 118.9))
        assertEquals("119 m", elevationDistanceLabel(118.9, 118.9))
        assertEquals("4.50 km", elevationDistanceLabel(4500.0, 5500.0))
        assertEquals("1.00 km", elevationDistanceLabel(1000.0, 1000.0))
    }
}
