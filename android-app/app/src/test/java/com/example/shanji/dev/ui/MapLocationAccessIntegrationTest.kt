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
import org.robolectric.shadows.ShadowSystemClock

/** Real VM + platform controller + main queue. SDK readiness and sensor fixes are simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapLocationAccessIntegrationTest {
    private lateinit var app: Application
    private lateinit var manager: LocationManager
    private lateinit var model: MapViewModel
    private val store = ViewModelStore()
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        manager = app.getSystemService(LocationManager::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        model = MapViewModel(app, MapLocationController(app),
            MapScreenState(hasKey = true, consentAccepted = true, mapReady = true))
        store.put("map", model)
        model.onMapVisible(); model.onMapForeground(true); model.onSurfaceReady()
    }
    @After fun cleanup() { store.clear(); main.idle() }
    private fun listeners() = shadowOf(manager).getRequestLocationUpdateListeners()
    private fun fix(provider: String) = Location(provider).apply {
        latitude = 31.2; longitude = 121.4; accuracy = 40f
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }
    private fun completeGpsWithoutPageDispatch() {
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
    }
    private fun coarseOnly() = shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
    @Test fun olderGoodGpsAfterPoorObservationCannotPublishUntilTwoNewGoodFixes() {
        model.requestCurrentLocation()
        main.idleFor(Duration.ofSeconds(1))
        val delayedGood = fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f }
        main.idleFor(Duration.ofSeconds(1))
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 80f })
        listeners().single().onLocationChanged(delayedGood)
        main.idleFor(Duration.ofSeconds(1))
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        main.idle()
        assertTrue(model.state.locating)
        assertNull(model.state.locationFix)
        assertEquals(0L, model.state.locationRequestId)
        assertEquals(0L, model.state.routeCameraRequestId)
        assertFalse(listeners().isEmpty())
        main.idleFor(Duration.ofSeconds(1))
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        main.idle()
        assertFalse(model.state.locating)
        assertNotNull(model.state.locationFix)
        assertEquals(1L, model.state.locationRequestId)
        assertTrue(listeners().isEmpty())
    }
    @Test fun gpsReenableDoesNotPublishOrMoveCameraUntilTwoNewObservations() {
        model.requestCurrentLocation()
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        main.idleFor(Duration.ofSeconds(1))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        main.idle()
        main.idleFor(Duration.ofSeconds(1))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        main.idle()
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        main.idle()
        assertTrue(model.state.locating)
        assertNull(model.state.locationFix)
        assertEquals(0L, model.state.locationRequestId)
        assertEquals(0L, model.state.routeCameraRequestId)
        assertFalse(listeners().isEmpty())
        main.idleFor(Duration.ofSeconds(1))
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        main.idle()
        assertFalse(model.state.locating)
        assertNotNull(model.state.locationFix)
        assertEquals(1L, model.state.locationRequestId)
        assertEquals(0L, model.state.routeCameraRequestId)
        assertTrue(listeners().isEmpty())
    }
    @Test fun lateFreshConfirmationFailsWithoutCameraMovementAndExplicitRetryRecovers() {
        model.requestCurrentLocation()
        main.idleFor(Duration.ofSeconds(28))
        val expiredListener = listeners().single()
        expiredListener.onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        expiredListener.onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        assertTrue(listeners().isEmpty())
        main.idle()
        assertFalse(model.state.locating)
        assertNull(model.state.locationFix)
        assertEquals(0L, model.state.locationRequestId)
        assertEquals(0L, model.state.routeCameraRequestId)
        assertTrue(model.state.locationMessage!!.contains("30秒"))
        val failed = model.state
        main.idleFor(Duration.ofSeconds(1))
        assertSame(failed, model.state)
        assertTrue(listeners().isEmpty())
        model.requestCurrentLocation()
        expiredListener.onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        main.idle()
        assertTrue(model.state.locating)
        assertNull(model.state.locationFix)
        completeGpsWithoutPageDispatch()
        main.idle()
        assertNotNull(model.state.locationFix)
        assertEquals(1L, model.state.locationRequestId)
        assertTrue(listeners().isEmpty())
    }
    @Test fun sensorAgeAndPageDelayAreCheckedTogetherBeforePublishing() {
        model.requestCurrentLocation()
        main.idleFor(Duration.ofSeconds(1))
        val observation = fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f }
        listeners().single().onLocationChanged(Location(observation).apply { elapsedRealtimeNanos -= 1_000_000_000L })
        main.idleFor(Duration.ofSeconds(7))
        listeners().single().onLocationChanged(observation)
        assertTrue(listeners().isEmpty())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(4))
        main.idle()
        assertNull(model.state.locationFix)
        assertEquals(0L, model.state.locationRequestId)
        assertTrue(model.state.locationMessage!!.contains("过期"))
        assertFalse(model.state.locating)
        assertTrue(listeners().isEmpty())
    }

    @Test fun totalObservationAgeIncludesTenSecondsButNotOneMillisecondMore() {
        for (extraMillis in listOf(0L, 1L)) {
            model.requestCurrentLocation()
            main.idleFor(Duration.ofSeconds(1))
            val observation = fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f }
            listeners().single().onLocationChanged(Location(observation).apply { elapsedRealtimeNanos -= 1_000_000_000L })
            main.idleFor(Duration.ofSeconds(7))
            listeners().single().onLocationChanged(observation)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(3).plusMillis(extraMillis))
            main.idle()
            if (extraMillis == 0L) assertNotNull(model.state.locationFix)
            else {
                assertNull(model.state.locationFix)
                assertTrue(model.state.locationMessage!!.contains("过期"))
            }
            assertEquals(1L, model.state.locationRequestId)
            assertTrue(listeners().isEmpty())
        }
    }

    @Test fun completedFixDelayedInPageQueueIsRejectedWithoutMovingCameraOrRestartingListener() {
        model.requestCurrentLocation()
        completeGpsWithoutPageDispatch()
        assertTrue(listeners().isEmpty())
        assertTrue(model.state.locating)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
        main.idle()
        assertFalse(model.state.locating)
        assertNull(model.state.locationFix)
        assertEquals(0L, model.state.locationRequestId)
        assertTrue(model.state.locationMessage!!.contains("过期"))
        assertTrue(listeners().isEmpty())
        val expired = model.state
        main.idleFor(Duration.ofSeconds(31))
        assertSame(expired, model.state)
        model.requestCurrentLocation()
        completeGpsWithoutPageDispatch()
        main.idle()
        assertNotNull(model.state.locationFix)
        assertEquals(1L, model.state.locationRequestId)
        assertTrue(listeners().isEmpty())
    }

    @Test fun pageQueueFreshnessIncludesTenSecondsButRejectsOneMillisecondBeyond() {
        model.requestCurrentLocation()
        completeGpsWithoutPageDispatch()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        main.idle()
        assertNotNull(model.state.locationFix)
        assertEquals(1L, model.state.locationRequestId)
        model.requestCurrentLocation()
        completeGpsWithoutPageDispatch()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10).plusMillis(1))
        main.idle()
        assertNull(model.state.locationFix)
        assertEquals(1L, model.state.locationRequestId)
        assertTrue(model.state.locationMessage!!.contains("过期"))
    }
    private fun retryAndAcceptNetwork() {
        assertFalse(model.requestCurrentLocation())
        assertTrue(model.state.locating)
        assertFalse(listeners().isEmpty())
        shadowOf(manager).simulateLocation(fix(LocationManager.GPS_PROVIDER))
        main.idle()
        assertNull(model.state.locationFix)
        assertTrue(model.state.locating)
        shadowOf(manager).simulateLocation(fix(LocationManager.NETWORK_PROVIDER))
        main.idle()
        assertTrue(model.state.locationFix!!.approximate)
        assertTrue(model.state.locationMessage!!.contains("大致位置"))
        assertFalse(model.state.locating)
        assertTrue(listeners().isEmpty())
        val completedRequestId = model.state.locationRequestId
        main.idleFor(Duration.ofSeconds(31))
        assertNull(model.state.locationFix)
        assertTrue(model.state.locationMessage!!.contains("过期"))
        assertEquals(completedRequestId, model.state.locationRequestId)
        assertFalse(model.state.locating)
        assertTrue(listeners().isEmpty())
    }

    @Test fun preciseDowngradeEndsRequestRejectsOldGpsThenExplicitCoarseRetryWorks() {
        model.requestCurrentLocation()
        val old = listeners().single()
        coarseOnly()
        main.idleFor(Duration.ofMillis(500))
        assertFalse(model.state.locating)
        assertNull(model.state.locationFix)
        assertTrue(model.state.locationMessage!!.contains("已改变"))
        assertTrue(listeners().isEmpty())
        val failed = model.state
        old.onLocationChanged(fix(LocationManager.GPS_PROVIDER))
        main.idle()
        assertSame(failed, model.state)
        model.onMapForeground(false); model.onMapForeground(true)
        assertTrue(listeners().isEmpty())
        retryAndAcceptNetwork()
    }

    @Test fun downgradeAfterControllerFoundBeforeVmPostCannotPublishPreciseMarker() {
        model.requestCurrentLocation()
        // Confirm two GPS observations; the second finishes before VM delivery is posted.
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        main.idleFor(Duration.ofSeconds(1))
        listeners().single().onLocationChanged(fix(LocationManager.GPS_PROVIDER).apply { accuracy = 8f })
        assertTrue(listeners().isEmpty())
        assertTrue(model.state.locating)
        coarseOnly()
        main.idle()
        assertNull(model.state.locationFix)
        assertFalse(model.state.locating)
        assertEquals(0L, model.state.locationRequestId)
        assertTrue(model.state.locationMessage!!.contains("已改变"))
        retryAndAcceptNetwork()
    }

    @Test fun unavailableCoarseProviderDoesNotUseGpsAndExplicitRetryRecovers() {
        coarseOnly()
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
        model.requestCurrentLocation()
        main.idle()
        assertFalse(model.state.locating)
        assertNull(model.state.locationFix)
        assertTrue(model.state.locationMessage!!.contains("大致位置提供者不可用"))
        assertTrue(listeners().isEmpty())
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        main.idle()
        assertTrue(listeners().isEmpty()) // Availability alone never replays an old user click.
        retryAndAcceptNetwork()
    }
}
