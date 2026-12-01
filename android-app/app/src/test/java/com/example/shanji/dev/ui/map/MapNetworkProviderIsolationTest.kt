package com.example.shanji.dev.ui.map

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import com.example.shanji.dev.ui.MapScreenState
import com.example.shanji.dev.ui.MapViewModel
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

/** Real platform controller/main queue; first two cases include the actual VM. Fixes/SDK readiness are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapNetworkProviderIsolationTest {
    private lateinit var app: Application
    private lateinit var manager: LocationManager
    private lateinit var source: MapLocationController
    private lateinit var model: MapViewModel
    private val store = ViewModelStore()
    private val results = mutableListOf<MapLocationResult>()
    private val main get() = shadowOf(Looper.getMainLooper())
    private fun listeners() = shadowOf(manager).getRequestLocationUpdateListeners()
    private fun fix(provider: String = LocationManager.NETWORK_PROVIDER) = Location(provider).apply {
        latitude = 31.2; longitude = 121.4
        accuracy = if (provider == LocationManager.GPS_PROVIDER) 8f else 80f
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }
    private fun network(enabled: Boolean) = shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, enabled)
    private fun gps(enabled: Boolean) = shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, enabled)
    private fun coarse() = shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
    private fun noPublishedPosition() {
        main.idle()
        assertTrue(model.state.locating)
        assertNull(model.state.locationFix)
        assertEquals(0L, model.state.locationRequestId)
        assertEquals(0L, model.state.routeCameraRequestId)
        assertEquals(1, listeners().size)
    }
    private fun publishNetwork() {
        val fresh = fix().apply { latitude = 31.2005 }
        listeners().single().onLocationChanged(fresh)
        main.idle()
        assertFalse(model.state.locating)
        assertEquals(fresh.latitude, model.state.locationFix!!.coordinate.latitudeDeg, 0.0)
        assertEquals(1L, model.state.locationRequestId)
        assertEquals(0L, model.state.routeCameraRequestId)
        assertTrue(listeners().isEmpty())
    }

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        manager = app.getSystemService(LocationManager::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(manager).setLocationEnabled(true)
        gps(true); network(true)
        source = MapLocationController(app)
        model = MapViewModel(app, source, MapScreenState(hasKey = true, consentAccepted = true, mapReady = true))
        store.put("map", model)
        model.onMapVisible(); model.onMapForeground(true); model.onSurfaceReady()
    }
    @After fun cleanup() { store.clear(); source.cancel(); main.idle() }

    @Test fun disabledNetworkRejectsQueuedFix() {
        coarse()
        model.requestCurrentLocation()
        val active = listeners().single()
        main.idleFor(Duration.ofMillis(100))
        val queued = fix()
        main.idleFor(Duration.ofMillis(100))
        network(false); main.idle()
        assertTrue(source.access().enabled) // Master/GPS remain on; this is not permission/system-off failure.
        assertTrue(manager.isProviderEnabled(LocationManager.GPS_PROVIDER))
        assertFalse(manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
        active.onLocationChanged(queued)
        noPublishedPosition()
        network(true); main.idle()
        publishNetwork()
        assertTrue(model.state.locationFix!!.approximate)
    }

    @Test fun networkRestartRejectsOldFix() {
        gps(false) // Precise permission, but this request actually subscribes only to NETWORK.
        model.requestCurrentLocation()
        val active = listeners().single()
        main.idleFor(Duration.ofMillis(100))
        val queued = fix()
        main.idleFor(Duration.ofMillis(100))
        network(false); main.idle()
        main.idleFor(Duration.ofMillis(100))
        network(true); main.idle()
        assertTrue(source.access().enabled)
        assertTrue(manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
        active.onLocationChanged(queued)
        noPublishedPosition()
        publishNetwork() // A post-enable observation still completes immediately, without a GPS pair.
        assertFalse(model.state.locationFix!!.approximate)
    }

    @Test fun disabledCacheCannotFallback() {
        source.request(results::add)
        val active = listeners().single()
        main.idleFor(Duration.ofSeconds(24))
        active.onLocationChanged(fix())
        assertTrue(results.isEmpty()) // GPS confirmation is pending; the NETWORK fix is only a candidate.
        main.idleFor(Duration.ofSeconds(1))
        network(false); main.idle()
        gps(false); main.idle()
        assertTrue(source.access().enabled)
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(1, results.size)
        assertTrue("Disabled NETWORK candidate must not become a timeout position", results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun queuedDisableCannotFallback() {
        source.request(results::add)
        val active = listeners().single()
        main.idleFor(Duration.ofSeconds(24))
        active.onLocationChanged(fix())
        assertTrue(results.isEmpty())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        network(false); gps(false)
        assertTrue(source.access().enabled)
        assertFalse(manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
        // Provider events and timeout are queued. A late callback can execute before them.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        active.onLocationChanged(fix())
        assertEquals(1, results.size)
        assertTrue("Timeout must inspect current provider state even before disable events run", results.single() is MapLocationResult.Failed)
        main.idle()
        assertEquals(1, results.size)
        assertTrue(listeners().isEmpty())
    }

    @Test fun networkRestartKeepsGpsPair() {
        source.request(results::add)
        val active = listeners().single()
        active.onLocationChanged(fix(LocationManager.GPS_PROVIDER))
        assertTrue(results.isEmpty())
        main.idleFor(Duration.ofMillis(250))
        network(false); main.idle()
        main.idleFor(Duration.ofMillis(250))
        network(true); main.idle()
        main.idleFor(Duration.ofMillis(500))
        val confirmed = fix(LocationManager.GPS_PROVIDER)
        active.onLocationChanged(confirmed)
        val found = results.single() as MapLocationResult.Found
        assertEquals(confirmed.elapsedRealtimeNanos, found.observedAtElapsedRealtimeNanos)
        assertEquals(confirmed.latitude, found.fix.coordinate.latitudeDeg, 0.0)
        assertTrue(listeners().isEmpty())
    }

    @Test fun networkRestartKeepsDeadline() {
        coarse()
        source.request(results::add)
        val old = listeners().single()
        main.idleFor(Duration.ofSeconds(28))
        network(false); main.idle()
        main.idleFor(Duration.ofSeconds(1))
        network(true); main.idle()
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(1, results.size)
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
        old.onLocationChanged(fix())
        assertEquals(1, results.size)
        source.request(results::add)
        val fresh = fix()
        listeners().single().onLocationChanged(fresh)
        val found = results[1] as MapLocationResult.Found
        assertEquals(fresh.elapsedRealtimeNanos, found.observedAtElapsedRealtimeNanos)
        assertTrue(found.fix.approximate)
        assertTrue(listeners().isEmpty())
    }
}
