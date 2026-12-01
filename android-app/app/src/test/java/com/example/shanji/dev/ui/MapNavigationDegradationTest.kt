package com.example.shanji.dev.ui

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapNavigationDegradationTest {
    private lateinit var app: Application
    private lateinit var manager: LocationManager
    private lateinit var controller: MapLocationController
    private lateinit var model: MapViewModel
    private val store = ViewModelStore()
    private val main get() = shadowOf(Looper.getMainLooper())
    private fun activate(vm: MapViewModel) {
        vm.onMapVisible(); vm.onMapForeground(true); vm.onSurfaceReady()
    }
    private fun ready() = MapScreenState(hasKey = true, consentAccepted = true, mapReady = true)
    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        manager = app.getSystemService(LocationManager::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        controller = MapLocationController(app)
        model = MapViewModel(app, controller, ready())
        store.put("map", model); activate(model)
    }
    @After fun cleanup() { store.clear(); main.idle() }
    private fun listener() = shadowOf(manager).getRequestLocationUpdateListeners().single()
    private fun location(provider: String = LocationManager.GPS_PROVIDER) = Location(provider).apply {
        latitude = 30.0; longitude = 120.0; accuracy = 8f
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }
    private fun complete(): Location {
        model.requestCurrentLocation()
        listener().onLocationChanged(location())
        main.idleFor(Duration.ofSeconds(1))
        val last = location()
        listener().onLocationChanged(last); main.idle()
        return last
    }

    @Test fun sourceWithoutCallbackTimesOutWithoutInventingDiagnostics() {
        val silent = object : MapLocationSource {
            override fun access() = MapLocationAccess(true, true, true)
            override fun request(callback: (MapLocationResult) -> Unit) = Unit
            override fun cancel() = Unit
        }
        val vm = MapViewModel(app, silent, ready()); store.put("silent", vm); activate(vm)
        vm.requestCurrentLocation()
        main.idleFor(Duration.ofSeconds(30))
        assertFalse(vm.state.locating)
        assertEquals("REQUEST_TIMEOUT", vm.navigationSnapshot.reason)
        assertNull(vm.state.locationDiagnostics)
        assertNull(vm.state.publishedAtElapsedNanos)
    }

    @Test fun lateGpsFromAlternativeSourceCannotBypassVmDeadlineBeforeWatchdogDispatch() {
        var callback: ((MapLocationResult) -> Unit)? = null
        val source = object : MapLocationSource {
            override fun access() = MapLocationAccess(true, true, true)
            override fun request(completion: (MapLocationResult) -> Unit) { callback = completion }
            override fun cancel() = Unit
        }
        val vm = MapViewModel(app, source, ready()); store.put("late", vm); activate(vm)
        vm.requestCurrentLocation()
        // Advance the monotonic clock with the watchdog still queued, then invoke the seam.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        val now = SystemClock.elapsedRealtimeNanos()
        callback!!(MapLocationResult.Found(MapLocationFix(
            com.example.shanji.dev.domain.track.Wgs84Coordinate(30.0, 120.0), 8f, false), now,
            MapLocationObservation(LocationManager.GPS_PROVIDER, now, 1L, null, null)))
        main.idle()
        assertNull(vm.navigationSnapshot.fix)
        assertNull(vm.state.locationFix)
        assertNull(vm.state.publishedAtElapsedNanos)
        assertEquals(0L, vm.state.locationRequestId)
        assertEquals("REQUEST_TIMEOUT", vm.navigationSnapshot.reason)
        assertFalse(vm.state.locating)
    }

    @Test fun noCallbacksHasRealThirtySecondWaitAndFreezesAtCompletion() {
        model.requestCurrentLocation()
        main.idleFor(Duration.ofSeconds(30))
        val summary = requireNotNull(model.state.locationDiagnostics)
        assertEquals(0L, summary.observedCallbacks)
        assertEquals(30_000_000_000L, summary.longestGapNanos)
        main.idleFor(Duration.ofSeconds(5))
        assertEquals(summary.longestGapNanos, controller.diagnostics!!.longestGapNanos)
        assertEquals("REQUEST_TIMEOUT", model.navigationSnapshot.reason)
    }

    @Test fun gpsDisabledWhileNetworkEnabledImmediatelyDegradesAndExplicitRetryNeedsTwoNewPoints() {
        complete()
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        assertEquals("GPS_DISABLED", model.navigationSnapshot.reason)
        main.idleFor(Duration.ofMillis(500))
        assertNull(model.state.locationFix)
        assertEquals("GPS_DISABLED", model.state.navigationSnapshot.reason)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        main.idle()
        assertNull(model.navigationSnapshot.fix)
        assertTrue(shadowOf(manager).getRequestLocationUpdateListeners().isEmpty())
        model.requestCurrentLocation()
        listener().onLocationChanged(location()); main.idle()
        assertNull(model.navigationSnapshot.fix)
        assertTrue(model.state.locating)
        main.idleFor(Duration.ofSeconds(1))
        listener().onLocationChanged(location()); main.idle()
        assertEquals(NavigationStatus.UNCERTAIN, model.navigationSnapshot.status)
    }

    @Test fun oldCallbackCannotChangeNewRequestCountsOrRecoverCancelledNavigation() {
        model.requestCurrentLocation(); val old = listener()
        old.onLocationChanged(location())
        model.cancelCurrentLocation()
        assertEquals("CANCELLED", model.navigationSnapshot.reason)
        model.requestCurrentLocation()
        val generation = controller.diagnostics!!.requestGeneration
        old.onLocationChanged(location())
        main.idleFor(Duration.ofMillis(500))
        assertEquals(generation, controller.diagnostics!!.requestGeneration)
        assertEquals(0L, model.state.locationDiagnostics!!.observedCallbacks)
        assertNull(model.navigationSnapshot.fix)
    }

    @Test fun rejectionChronologyAndPendingCountsAreDisjoint() {
        model.requestCurrentLocation()
        val active = listener()
        active.onLocationChanged(location("fused"))
        main.idleFor(Duration.ofSeconds(1))
        val earlier = location()
        main.idleFor(Duration.ofSeconds(1))
        active.onLocationChanged(location().apply { accuracy = 80f })
        active.onLocationChanged(earlier)
        main.idleFor(Duration.ofMillis(1))
        active.onLocationChanged(location())
        main.idleFor(Duration.ofMillis(500))
        val summary = model.state.locationDiagnostics!!
        assertEquals(4L, summary.observedCallbacks)
        assertEquals(0L, summary.accepted)
        assertEquals(2L, summary.rejected)
        assertEquals(2L, summary.unknown)
        assertEquals("GPS_OUT_OF_ORDER", summary.lastRejectionReason)
        assertEquals(summary.observedCallbacks, summary.accepted + summary.rejected + summary.unknown)
        assertEquals("QUALITY_REJECTED_WAITING", model.navigationSnapshot.reason)
        assertTrue(model.state.locationMessage!!.contains("忽略"))
    }

    @Test fun confirmedGpsHasOneAcceptedOnePendingAndKeepsPublicationSeparate() {
        model.requestCurrentLocation()
        listener().onLocationChanged(location())
        main.idleFor(Duration.ofSeconds(1))
        val observed = location()
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        listener().onLocationChanged(observed)
        ShadowSystemClock.advanceBy(Duration.ofMillis(300))
        main.idle()
        val fix = model.navigationSnapshot.fix!!
        assertEquals(observed.elapsedRealtimeNanos + 200_000_000L, fix.receivedElapsedRealtimeNanos)
        assertEquals(observed.elapsedRealtimeNanos + 500_000_000L, model.state.publishedAtElapsedNanos)
        val summary = model.state.locationDiagnostics!!
        assertEquals(2L, summary.observedCallbacks)
        assertEquals(1L, summary.accepted)
        assertEquals(1L, summary.unknown)
        assertEquals(0L, summary.rejected)
        assertEquals(1_000_000_000L, summary.longestGapNanos)
    }

    @Test fun networkDisplayDoesNotCountAsGpsAccepted() {
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        model.requestCurrentLocation()
        listener().onLocationChanged(location(LocationManager.NETWORK_PROVIDER)); main.idle()
        val summary = model.state.locationDiagnostics!!
        assertEquals(1L, summary.observedCallbacks)
        assertEquals(0L, summary.accepted)
        assertEquals(1L, summary.unknown)
        assertNull(model.navigationSnapshot.fix)
        assertNotNull(model.state.displayOnlyLocationFix)
    }

    @Test fun permissionLossAndHiddenPageInvalidateWaitingGeneration() {
        model.requestCurrentLocation(); val old = listener()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        main.idleFor(Duration.ofMillis(500))
        assertFalse(model.state.locating)
        assertEquals("LOCATION_ACCESS_CHANGED", model.navigationSnapshot.reason)
        old.onLocationChanged(location()); main.idle()
        assertNull(model.navigationSnapshot.fix)
        model.onMapHidden()
        assertNull(model.state.locationFix)
        assertTrue(shadowOf(manager).getRequestLocationUpdateListeners().isEmpty())
    }

    @Test fun newPermissionRequestDoesNotReuseOldDiagnosticOrPublicationMetadata() {
        complete()
        assertNotNull(model.state.locationDiagnostics)
        assertNotNull(model.state.publishedAtElapsedNanos)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertTrue(model.requestCurrentLocation())
        assertNull(model.state.locationDiagnostics)
        assertNull(model.state.publishedAtElapsedNanos)
        model.onMapForeground(false)
        assertNull(model.state.locationDiagnostics)
        assertTrue(model.state.awaitingLocationPermission)
        model.onMapHidden()
        assertNull(model.state.locationDiagnostics)
    }

    @Test fun cancelCapturesLastCallbacksAndTailWaitBeforeAnyPeriodicPoll() {
        model.requestCurrentLocation()
        val active = listener()
        active.onLocationChanged(location())
        ShadowSystemClock.advanceBy(Duration.ofMillis(250))
        active.onLocationChanged(location().apply { accuracy = 80f })
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        model.cancelCurrentLocation()
        val final = requireNotNull(model.state.locationDiagnostics)
        assertEquals(2L, final.observedCallbacks)
        assertEquals(1L, final.unknown)
        assertEquals(1L, final.rejected)
        assertEquals(450_000_000L, final.longestGapNanos)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(final.longestGapNanos, controller.diagnostics!!.longestGapNanos)
        assertEquals(final, model.state.locationDiagnostics)
    }

    @Test fun permissionRevocationCapturesTerminalWaitAndPendingCallback() {
        model.requestCurrentLocation()
        listener().onLocationChanged(location())
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        main.idleFor(Duration.ofMillis(500))
        val final = requireNotNull(model.state.locationDiagnostics)
        assertEquals(1L, final.observedCallbacks)
        assertEquals(1L, final.unknown)
        assertEquals(500_000_000L, final.longestGapNanos)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(final.longestGapNanos, controller.diagnostics!!.longestGapNanos)
        assertEquals("LOCATION_ACCESS_CHANGED", model.navigationSnapshot.reason)
    }

    @Test fun confirmedButUnpublishedGpsIsRejectedWhenCancelledOrHidden() {
        for (hidePage in listOf(false, true)) {
            activate(model)
            model.requestCurrentLocation()
            listener().onLocationChanged(location())
            main.idleFor(Duration.ofSeconds(1))
            listener().onLocationChanged(location())
            // Confirmation is terminal in the controller, while its UI post is still pending.
            assertEquals(1L, controller.diagnostics!!.accepted)
            assertTrue(model.state.locating)
            if (hidePage) model.onMapHidden() else model.cancelCurrentLocation()
            val terminal = requireNotNull(model.state.locationDiagnostics)
            assertEquals(2L, terminal.observedCallbacks)
            assertEquals(0L, terminal.accepted)
            assertEquals(1L, terminal.rejected)
            assertEquals(1L, terminal.unknown)
            assertEquals("UI_PUBLICATION_REJECTED", terminal.lastRejectionReason)
            main.idle()
            assertNull(model.navigationSnapshot.fix)
            assertNull(model.state.publishedAtElapsedNanos)
            assertEquals(0L, model.state.locationRequestId)
            assertEquals(terminal, model.state.locationDiagnostics)
            assertEquals(1L, controller.diagnostics!!.accepted)
        }
    }

    @Test fun confirmedGpsRevokedBeforePageDispatchIsReclassifiedAsPublicationRejected() {
        model.requestCurrentLocation()
        listener().onLocationChanged(location())
        main.idleFor(Duration.ofSeconds(1))
        listener().onLocationChanged(location())
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        main.idle()
        assertNull(model.navigationSnapshot.fix)
        assertEquals("LOCATION_ACCESS_CHANGED", model.navigationSnapshot.reason)
        val final = requireNotNull(model.state.locationDiagnostics)
        assertEquals(0L, final.accepted)
        assertEquals(1L, final.rejected)
        assertEquals(1L, final.unknown)
        assertEquals(2L, final.observedCallbacks)
        assertEquals("UI_PUBLICATION_REJECTED", final.lastRejectionReason)
        assertEquals(1L, controller.diagnostics!!.accepted)
    }

    @Test fun controllerConfirmationExpiredInUiQueueIsPublicationRejectionOnlyInUiSummary() {
        model.requestCurrentLocation()
        listener().onLocationChanged(location())
        main.idleFor(Duration.ofSeconds(1))
        listener().onLocationChanged(location())
        // Controller completed, but the page callback has not been dispatched.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
        main.idle()
        assertNull(model.navigationSnapshot.fix)
        assertNull(model.state.locationFix)
        assertNull(model.state.publishedAtElapsedNanos)
        val final = requireNotNull(model.state.locationDiagnostics)
        assertEquals(2L, final.observedCallbacks)
        assertEquals(0L, final.accepted)
        assertEquals(1L, final.rejected)
        assertEquals(1L, final.unknown)
        assertEquals(final.observedCallbacks, final.accepted + final.rejected + final.unknown)
        assertEquals("UI_PUBLICATION_REJECTED", final.lastRejectionReason)
        assertEquals(1L, controller.diagnostics!!.accepted)
        assertEquals(0L, controller.diagnostics!!.rejected)
        model.onMapHidden()
        assertEquals(final, model.state.locationDiagnostics) // Later cleanup must not undo reclassification.
    }

    @Test fun expirationStillUsesObservationAndNeverRenewsAfterRouteChange() {
        val last = complete()
        main.idleFor(Duration.ofSeconds(9))
        model.onTrackSourceChanged()
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(NavigationStatus.STALE, model.navigationSnapshot.status)
        assertEquals(last.elapsedRealtimeNanos, model.navigationSnapshot.fix!!.observedElapsedRealtimeNanos)
        main.idleFor(Duration.ofSeconds(19))
        assertNull(model.state.locationFix)
        assertNull(model.state.publishedAtElapsedNanos)
    }
}
