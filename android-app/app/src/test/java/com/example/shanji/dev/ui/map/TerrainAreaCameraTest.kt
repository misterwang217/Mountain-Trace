package com.example.shanji.dev.ui.map

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.ln

/** Pure fit math using SDK-projected pixel inputs; no native SDK camera simulation. */
class TerrainAreaCameraTest {
    private val area=ElevationTerrainArea("山地",listOf(
        AMapDisplayCoordinate(30.0,118.0),AMapDisplayCoordinate(30.0,118.1),
        AMapDisplayCoordinate(30.1,118.1),AMapDisplayCoordinate(30.1,118.0)),ElevationTerrainZoom(11,16))
    private val pixels=listOf(1000000 to -350000,1004000 to -350000,1004000 to -342000,1000000 to -342000)
    @Test fun remotePackageTargetAndFitAreComputedTogetherUsingActualPixelScale() {
        val target=terrainAreaCamera(area,16f,pixels,1000,800)!!
        assertEquals(118.05,target.longitude,1e-9)
        assertTrue(target.latitude in 30.0..30.1)
        assertEquals((16+ln(728.0/8000)/ln(2.0)).toFloat(),target.zoom,1e-5f)
        // Translation in screen space cannot change geographic target or fitted zoom.
        val translated=pixels.map { (it.first-2000000) to (it.second+500000) }
        assertEquals(target,terrainAreaCamera(area,16f,translated,1000,800))
    }
    @Test fun respectsLoadedZoomLimitsWithoutLosingPackageCenter() {
        assertEquals(11f,terrainAreaCamera(area,11f,pixels,200,200)!!.zoom)
        val tiny=listOf(0 to 0,1 to 0,1 to 1,0 to 1)
        assertEquals(16f,terrainAreaCamera(area,16f,tiny,1000,800)!!.zoom)
        assertEquals(118.05,terrainAreaCamera(area,11f,pixels,200,200)!!.longitude,1e-9)
    }
    @Test fun rejectsMissingProjectionInvalidZoomOrUnusableSurface() {
        assertNull(terrainAreaCamera(area,16f,pixels,0,800))
        assertNull(terrainAreaCamera(area,16f,pixels,1000,72))
        assertNull(terrainAreaCamera(area,Float.NaN,pixels,1000,800))
        assertNull(terrainAreaCamera(area,16f,emptyList(),1000,800))
    }
    @Test fun datelineCenterDoesNotJumpToGreenwich() {
        val crossing=area.copy(boundary=listOf(AMapDisplayCoordinate(30.0,179.8),
            AMapDisplayCoordinate(30.0,-179.8),AMapDisplayCoordinate(30.1,-179.8),AMapDisplayCoordinate(30.1,179.8)))
        assertEquals(-180.0,terrainAreaCamera(crossing,16f,pixels,1000,800)!!.longitude,1e-9)
    }
}
