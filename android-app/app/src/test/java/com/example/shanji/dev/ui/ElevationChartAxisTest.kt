package com.example.shanji.dev.ui

import com.example.shanji.dev.domain.track.ElevationWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ElevationChartAxisTest {
    @Test fun labelledPlotAndTouchShareDistanceIncludingNonzeroWindowStart() {
        val window = ElevationWindow(4500.0, 5500.0)
        val axis = ElevationChartAxis(360f, 58f, 12f)
        for (distance in listOf(4500.0, 4750.0, 5000.0, 5500.0)) {
            assertEquals(distance, axis.distanceAt(axis.xAt(distance, window), window), 0.001)
        }
        assertEquals(4500.0, axis.distanceAt(58f, window), 0.0)
        assertEquals(5500.0, axis.distanceAt(348f, window), 0.0)
    }

    @Test fun tapsOnAxisGuttersClampToRouteWindowInsteadOfShiftingSelection() {
        val axis = ElevationChartAxis(360f, 58f, 12f)
        val window = ElevationWindow(800.0, 1300.0)
        assertEquals(800.0, axis.distanceAt(0f, window), 0.0)
        assertEquals(1300.0, axis.distanceAt(360f, window), 0.0)
    }

    @Test fun subMetreRouteStillUsesFullPlotAndZeroWidthDoesNotProduceNaN() {
        val axis = ElevationChartAxis(360f, 58f, 12f)
        val short = ElevationWindow(0.0, 0.4)
        assertEquals(axis.right, axis.xAt(0.4, short), 0f)
        assertEquals(0.2, axis.distanceAt(axis.xAt(0.2, short), short), 0.00001)
        val tiny = ElevationChartAxis(0f, 58f, 12f)
        assertTrue(tiny.xAt(0.0, ElevationWindow(0.0, 0.0)).isFinite())
        assertTrue(tiny.distanceAt(0f, ElevationWindow(0.0, 0.0)).isFinite())
    }
}
