package com.example.shanji.dev.ui

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import com.example.shanji.dev.ui.map.MapLocationController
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

/** Actual VM/controller/platform listener/main queue. SDK readiness and sensor values are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapPublishedLocationAccessTest {
    private lateinit var app: Application
    private lateinit var manager: LocationManager
    private lateinit var model: MapViewModel
    private val store = ViewModelStore()
    private val main get() = shadowOf(Looper.getMainLooper())
    private fun listeners() = shadowOf(manager).getRequestLocationUpdateListeners()
    private fun preciseAccess() = shadowOf(app).grantPermissions(
        Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    private fun coarseAccess() = shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
    private fun showPage() {
        model.onMapVisible(); model.onMapForeground(true); model.onSurfaceReady()
    }
    private fun newModel(): MapViewModel = MapViewModel(app, MapLocationController(app),
        MapScreenState(hasKey = true, consentAccepted = true, mapReady = true))
    private fun fix(provider: String) = Location(provider).apply {
        latitude = 31.2; longitude = 121.4
        accuracy = if (provider == LocationManager.GPS_PROVIDER) 8f else 120f
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }
    private fun publish(approximate: Boolean = false) {
        if (approximate) coarseAccess()
        assertFalse(model.requestCurrentLocation())
        val listener = listeners().single()
        if (approximate) {
            listener.onLocationChanged(fix(LocationManager.NETWORK_PROVIDER))
        } else {
            listener.onLocationChanged(fix(LocationManager.GPS_PROVIDER))
            main.idleFor(Duration.ofSeconds(1))
            listener.onLocationChanged(fix(LocationManager.GPS_PROVIDER))
        }
        main.idle()
        assertNotNull(model.state.locationFix)
        assertEquals(approximate, model.state.locationFix!!.approximate)
        assertTrue(listeners().isEmpty())
        assertFalse(model.state.locating)
    }
    private fun assertInvalidated(cameraId: Long) {
        main.idleFor(Duration.ofMillis(500))
        assertNull("Published fix must clear within one access-check interval", model.state.locationFix)
        assertFalse(model.state.locating)
        assertFalse(model.state.awaitingLocationPermission)
        assertEquals(cameraId, model.state.locationRequestId)
        assertTrue(model.state.locationMessage!!.contains("重新定位"))
        assertTrue(listeners().isEmpty())
    }
    private fun assertNoAutoRetry(cameraId: Long) {
        main.idleFor(Duration.ofMillis(500))
        assertNull(model.state.locationFix)
        assertEquals(cameraId, model.state.locationRequestId)
        assertFalse(model.state.locating)
        assertTrue(listeners().isEmpty())
    }

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        manager = app.getSystemService(LocationManager::class.java)
        preciseAccess()
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        model = newModel(); store.put("map", model); showPage()
    }
    @After fun cleanup() { store.clear(); main.idle() }

    @Test fun systemOffClearsFix() {
        publish()
        val cameraId = model.state.locationRequestId
        shadowOf(manager).setLocationEnabled(false)
        assertInvalidated(cameraId)
        shadowOf(manager).setLocationEnabled(true)
        assertNoAutoRetry(cameraId)
    }

    @Test fun downgradeClearsPreciseFix() {
        publish()
        val cameraId = model.state.locationRequestId
        coarseAccess()
        assertInvalidated(cameraId)
        preciseAccess()
        assertNoAutoRetry(cameraId)
    }

    @Test fun revokeClearsFix() {
        publish()
        val cameraId = model.state.locationRequestId
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertInvalidated(cameraId)
        preciseAccess()
        assertNoAutoRetry(cameraId)
    }

    @Test fun coarseAccessKeepsCoarseFix() {
        publish(approximate = true)
        val published = model.state
        main.idleFor(Duration.ofMillis(1000))
        assertSame(published.locationFix, model.state.locationFix)
        assertEquals(published.locationRequestId, model.state.locationRequestId)
        assertEquals(published.locationMessage, model.state.locationMessage)
        assertFalse(model.state.locating)
        assertTrue(listeners().isEmpty())
    }

    @Test fun upgradeDoesNotRefreshFix() {
        publish(approximate = true)
        val published = model.state
        preciseAccess()
        main.idleFor(Duration.ofMillis(500))
        assertSame(published.locationFix, model.state.locationFix)
        assertTrue(model.state.locationFix!!.approximate)
        assertEquals(published.locationRequestId, model.state.locationRequestId)
        assertFalse(model.state.locating)
        assertTrue(listeners().isEmpty())
    }

    @Test fun hiddenCheckCannotClearNewFix() {
        publish()
        val previousId = model.state.locationRequestId
        main.idleFor(Duration.ofMillis(200))
        model.onMapHidden()
        assertNull(model.state.locationFix)
        coarseAccess(); showPage(); publish(approximate = true)
        val fresh = model.state.locationFix
        assertTrue(model.state.locationRequestId > previousId)
        // The old precise-result check would see lost precise access, but cannot own this new fix.
        main.idleFor(Duration.ofMillis(1000))
        assertSame(fresh, model.state.locationFix)
        assertFalse(model.state.locating)
        assertTrue(listeners().isEmpty())
    }

    @Test fun clearStopsOldChecks() {
        publish()
        val oldModel = model
        store.clear()
        val afterClear = oldModel.state
        coarseAccess()
        model = newModel(); store.put("new-map", model); showPage(); publish(approximate = true)
        val fresh = model.state.locationFix
        main.idleFor(Duration.ofMillis(1000))
        assertSame(afterClear, oldModel.state)
        assertSame(fresh, model.state.locationFix)
        assertTrue(listeners().isEmpty())
    }
}
