package com.example.shanji.dev.ui

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.navigation.NavigationPositionSource
import com.example.shanji.dev.navigation.NavigationStatus
import com.example.shanji.dev.ui.map.*
import java.time.Duration
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/** Real controller/VM integration with simulated provider observations, not position truth. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapNavigationSnapshotTest {
    private lateinit var app: Application
    private lateinit var manager: LocationManager
    private lateinit var model: MapViewModel
    private val store = ViewModelStore()
    private val main get() = shadowOf(Looper.getMainLooper())
    private fun readyState() = MapScreenState(hasKey = true, consentAccepted = true, mapReady = true)
    private fun activate(vm: MapViewModel) {
        vm.onMapVisible(); vm.onMapForeground(true); vm.onSurfaceReady()
    }
    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        manager = app.getSystemService(LocationManager::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        model = MapViewModel(app, MapLocationController(app), readyState())
        store.put("map", model)
        activate(model)
    }
    @After fun cleanup() { store.clear(); main.idle() }
    private fun listener() = shadowOf(manager).getRequestLocationUpdateListeners().single()
    private fun location(provider: String = LocationManager.GPS_PROVIDER) = Location(provider).apply {
        latitude = 30.0; longitude = 120.0; accuracy = 8f
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }
    private fun completeGps(): Location {
        model.requestCurrentLocation()
        listener().onLocationChanged(location())
        main.idleFor(Duration.ofSeconds(1))
        val second = location().apply { speed = 2.5f; bearing = 135f }
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        listener().onLocationChanged(second)
        main.idle()
        return second
    }

    @Test fun gpsWithoutNetworkUsesSameCanonicalSnapshotAndOriginalTimes() {
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
        val observed = completeGps()
        val source: NavigationPositionSource = model
        assertSame(model.state.navigationSnapshot, source.navigationSnapshot)
        val navigation = requireNotNull(source.navigationSnapshot.fix)
        assertSame(navigation.coordinateWgs84, model.state.locationFix!!.coordinate)
        assertNull(model.state.displayOnlyLocationFix)
        assertEquals(observed.elapsedRealtimeNanos, navigation.observedElapsedRealtimeNanos)
        assertEquals(observed.elapsedRealtimeNanos + 200_000_000L, navigation.receivedElapsedRealtimeNanos)
        assertEquals(1L, navigation.generation)
        assertNull(navigation.sessionId)
        assertEquals(2.5f, navigation.speedMetersPerSecond!!, 0f)
        assertEquals(135f, navigation.bearingDegrees!!, 0f)
        assertEquals(NavigationStatus.UNCERTAIN, source.navigationSnapshot.status)
        assertTrue(shadowOf(manager).getRequestLocationUpdateListeners().isEmpty())
    }

    @Test fun networkIsDisplayOnlyAndNeverBecomesGpsNavigation() {
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        model.requestCurrentLocation()
        listener().onLocationChanged(location(LocationManager.NETWORK_PROVIDER))
        main.idle()
        assertNotNull(model.state.locationFix)
        assertSame(model.state.displayOnlyLocationFix, model.state.locationFix)
        assertTrue(model.state.locationMessage!!.contains("网络位置，仅供地图参考"))
        assertNull(model.navigationSnapshot.fix)
        assertEquals(NavigationStatus.UNAVAILABLE, model.navigationSnapshot.status)
    }

    @Test fun tenSecondStaleRetainsFixAndThirtySecondMarkerDoesNotRefreshOnRouteChange() {
        completeGps()
        val original = requireNotNull(model.navigationSnapshot.fix)
        main.idleFor(Duration.ofSeconds(9))
        model.onTrackSourceChanged()
        assertSame(original, model.navigationSnapshot.fix)
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(NavigationStatus.STALE, model.navigationSnapshot.status)
        assertSame(original, model.navigationSnapshot.fix)
        assertNotNull(model.state.locationFix)
        main.idleFor(Duration.ofSeconds(19))
        assertNull(model.navigationSnapshot.fix)
        assertNull(model.state.locationFix)
        assertTrue(shadowOf(manager).getRequestLocationUpdateListeners().isEmpty())
    }

    @Test fun cancelledOldListenerCannotOverwriteNewGeneration() {
        model.requestCurrentLocation()
        val old = listener()
        old.onLocationChanged(location())
        model.cancelCurrentLocation()
        assertNull(model.navigationSnapshot.fix)
        val next = completeGps()
        val original = model.navigationSnapshot
        old.onLocationChanged(location().apply { latitude = 31.0 })
        main.idle()
        assertSame(original, model.navigationSnapshot)
        assertEquals(next.elapsedRealtimeNanos, original.fix!!.observedElapsedRealtimeNanos)
        assertTrue(original.fix!!.generation > 1L)
    }

    @Test fun hiddenBackgroundAndClosedViewModelClearCanonicalState() {
        completeGps()
        model.onMapForeground(false)
        assertNull(model.navigationSnapshot.fix)
        activate(model)
        completeGps()
        model.onMapHidden()
        assertNull(model.navigationSnapshot.fix)
        activate(model)
        completeGps()
        store.clear()
        assertNull(model.navigationSnapshot.fix)
        assertNull(model.state.locationFix)
    }

    @Test fun permissionRevocationClearsBothNavigationAndDisplayMarker() {
        completeGps()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertNull(model.navigationSnapshot.fix) // Read-only consumer fails closed before the next timer.
        main.idleFor(Duration.ofMillis(500))
        assertNull(model.navigationSnapshot.fix)
        assertNull(model.state.locationFix)
        assertNull(model.state.displayOnlyLocationFix)
    }

    private class ImmediateSource : MapLocationSource {
        lateinit var result: MapLocationResult
        var currentAccess = MapLocationAccess(true, true, true)
        override fun access() = currentAccess
        override fun request(callback: (MapLocationResult) -> Unit) = callback(result)
        override fun cancel() = Unit
    }
    @Test fun legacyResultRemainsDisplayOnlyWithoutInventingGpsOrigin() {
        val source = ImmediateSource()
        source.result = MapLocationResult.Found(MapLocationFix(Wgs84Coordinate(30.0, 120.0), 8f, false),
            SystemClock.elapsedRealtimeNanos())
        val vm = MapViewModel(app, source, readyState())
        store.put("legacy", vm); activate(vm); vm.requestCurrentLocation(); main.idle()
        assertNull(vm.navigationSnapshot.fix)
        assertNotNull(vm.state.displayOnlyLocationFix)
        assertTrue(vm.state.locationMessage!!.contains("来源未确认，仅供地图参考"))
    }

    @Test fun coarseOrApproximateGpsClaimCannotPublishNavigationOrMarker() {
        for ((access, approximate) in listOf(
            MapLocationAccess(false, true, true) to false,
            MapLocationAccess(true, true, true) to true,
        )) {
            val source = ImmediateSource().apply { currentAccess = access }
            val now = SystemClock.elapsedRealtimeNanos()
            source.result = MapLocationResult.Found(
                MapLocationFix(Wgs84Coordinate(30.0, 120.0), 8f, approximate), now,
                MapLocationObservation(LocationManager.GPS_PROVIDER, now, 1L, null, null))
            val vm = MapViewModel(app, source, readyState())
            store.put("precision", vm); activate(vm); vm.requestCurrentLocation(); main.idle()
            assertNull(vm.navigationSnapshot.fix)
            assertNull(vm.state.locationFix)
            assertEquals(0L, vm.state.locationRequestId)
        }
    }

    @Test fun malformedMetadataIsRejectedInsteadOfManufacturingNavigation() {
        val now = SystemClock.elapsedRealtimeNanos()
        val metadata = MapLocationObservation(LocationManager.GPS_PROVIDER, now, 1L, null, null)
        val malformed = listOf(
            metadata.copy(receivedAtElapsedRealtimeNanos = now + 1_000_000_000L),
            metadata.copy(receivedAtElapsedRealtimeNanos = -1L),
            metadata.copy(requestGeneration = -1L),
            metadata.copy(provider = "fused"),
            metadata.copy(speedMetersPerSecond = Double.MAX_VALUE),
            metadata.copy(bearingDegrees = 360.0),
        )
        val source = ImmediateSource()
        val vm = MapViewModel(app, source, readyState())
        store.put("invalid", vm); activate(vm)
        for (item in malformed) {
            source.result = MapLocationResult.Found(MapLocationFix(Wgs84Coordinate(30.0, 120.0), 8f, false), now, item)
            vm.requestCurrentLocation(); main.idle()
            assertNull(vm.navigationSnapshot.fix)
            assertNull(vm.state.locationFix)
            assertEquals(0L, vm.state.locationRequestId)
            assertFalse(vm.state.locating)
        }
    }
}
