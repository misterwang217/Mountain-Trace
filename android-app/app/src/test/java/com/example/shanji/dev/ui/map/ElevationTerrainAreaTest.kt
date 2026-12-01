package com.example.shanji.dev.ui.map

import org.junit.Assert.*
import org.junit.Test

class ElevationTerrainAreaTest {
    private fun area(name: String = "山地") = ElevationTerrainArea(name, listOf(
        AMapDisplayCoordinate(30.0, 118.0), AMapDisplayCoordinate(30.0, 118.1),
        AMapDisplayCoordinate(30.1, 118.1), AMapDisplayCoordinate(30.1, 118.0)), ElevationTerrainZoom(11,16))
    @Test fun distantPackageRemainsAnIndividualTarget() {
        val mountain=area(); val city=ElevationTerrainArea("城区",listOf(
            AMapDisplayCoordinate(23.0,113.0),AMapDisplayCoordinate(23.0,113.1),
            AMapDisplayCoordinate(23.1,113.1),AMapDisplayCoordinate(23.1,113.0)),ElevationTerrainZoom(11,16))
        assertSame(mountain,currentTerrainArea(mountain,listOf(city,mountain)))
        assertSame(city,currentTerrainArea(city,listOf(city,mountain)))
        assertTrue(currentTerrainArea(mountain,listOf(city,mountain))!!.boundary.all { it.longitude >= 118 })
    }
    @Test fun closedOrReloadedIdenticalPackageCannotReplayOldIntent() {
        val old=area(); val reloaded=old.copy()
        assertEquals(old,reloaded)
        assertNull(currentTerrainArea(old,emptyList()))
        assertNull(currentTerrainArea(old,listOf(reloaded)))
        assertNull(currentTerrainArea(null,listOf(reloaded)))
        assertSame(reloaded,currentTerrainArea(reloaded,listOf(reloaded)))
    }
    @Test fun insufficientBoundaryIsRejected() {
        try { ElevationTerrainArea("缺少范围",emptyList(),ElevationTerrainZoom(11,16));fail("Invalid boundary") }
        catch (_: IllegalArgumentException) {}
    }
}
