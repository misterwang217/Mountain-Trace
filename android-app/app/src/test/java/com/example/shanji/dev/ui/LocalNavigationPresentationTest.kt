package com.example.shanji.dev.ui

import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.navigation.*
import com.example.shanji.dev.ui.map.localNavigationCoordinate
import com.example.shanji.dev.ui.map.MAP_LOCATION_MAX_AGE_NANOS
import org.junit.Assert.*
import org.junit.Test

class LocalNavigationPresentationTest {
    private fun snapshot(accuracy:Float?=8f) = NavigationSnapshot(
        NavigationFix(Wgs84Coordinate(30.0,120.0),10,10,NavigationFixSource.SYSTEM_GPS,1,
            reportedAccuracyMeters=accuracy,algorithmVersion="test"),NavigationStatus.UNCERTAIN,"GPS")
    @Test fun initializationOutlineDoesNotDisableDefaultSdkStartup() {
        val initializing=MapScreenState(hasKey=true,consentAccepted=true)
        assertTrue(shouldShowLocalMapOutline(initializing,false))
        assertFalse(shouldUseLocalNavigationMode(initializing,false))
        assertTrue(shouldUseLocalNavigationMode(initializing,true))
        assertTrue(shouldUseLocalNavigationMode(MapScreenState(),false))
    }
    @Test fun acceptedOriginalGpsIsShownButStaleFutureOrPoorQualityIsHidden() {
        val value=snapshot()
        assertEquals(value.fix!!.coordinateWgs84,localNavigationCoordinate(value,10))
        assertNull(localNavigationCoordinate(value,9))
        assertNull(localNavigationCoordinate(value,11+MAP_LOCATION_MAX_AGE_NANOS))
        assertNull(localNavigationCoordinate(snapshot(21f),10))
        assertNull(localNavigationCoordinate(snapshot(null),10))
        assertNull(localNavigationCoordinate(value.copy(status=NavigationStatus.UNAVAILABLE),10))
    }
}
