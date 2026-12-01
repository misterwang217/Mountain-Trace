package com.example.shanji.dev.ui.map

import com.example.shanji.dev.ui.map.terrain.TerrainCoverage
import org.junit.Assert.*
import org.junit.Test

class ElevationTerrainZoomTest {
    private val crop = doubleArrayOf(0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0)
    private val viewport = doubleArrayOf(0.2, 0.2, 0.8, 0.2, 0.8, 0.8, 0.2, 0.8)

    @Test fun fittedZoomIsAcceptedByActualCoverageClassifierAtBothLimits() {
        val range = ElevationTerrainZoom(11, 16)
        for (zoom in listOf(8f, 10.99f, 11f, 14.25f, 16f, 16.01f, 18f)) {
            val adjusted = range.clamp(zoom)
            assertEquals(TerrainCoverage.State.FULL, TerrainCoverage.classify(crop, viewport, adjusted))
        }
        assertEquals(11f, range.clamp(8f), 0f)
        assertEquals(16f, range.clamp(18f), 0f)
        assertEquals(14.25f, range.clamp(14.25f), 0f)
        assertEquals(TerrainCoverage.State.UNSUPPORTED_ZOOM, TerrainCoverage.classify(crop, viewport, 18f))
    }

    @Test fun adaptingScaleDoesNotPretendToSupplyDataOutsideCoverage() {
        val range = ElevationTerrainZoom(11, 16)
        val outside = viewport.map { it + 10 }.toDoubleArray()
        assertEquals(TerrainCoverage.State.OUTSIDE, TerrainCoverage.classify(crop, outside, range.clamp(18f)))
        for (zoom in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val adjusted = range.clamp(zoom)
            assertTrue(adjusted.isFinite())
            assertEquals(TerrainCoverage.State.FULL, TerrainCoverage.classify(crop, viewport, adjusted))
        }
    }
}
