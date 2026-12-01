package com.example.shanji.dev.ui

import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.navigation.RouteFollowingIndex
import com.example.shanji.dev.ui.map.*
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real VM lifecycle and queued callbacks, with a fake GPS source; no device or SDK surface. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapLocalNavigationTest {
    private val store = ViewModelStore()
    private val source = Source()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
    private fun model(initial: MapScreenState = MapScreenState(localNavigationMode = true),
        initializer: ((android.app.Application) -> Unit)? = null): MapViewModel =
        (if (initializer == null) MapViewModel(RuntimeEnvironment.getApplication(), source, initial)
        else MapViewModel(RuntimeEnvironment.getApplication(), source, initial, initializeMapSdk = initializer)).also {
            store.put("map", it); it.onMapVisible(); it.onMapForeground(true)
        }
    private fun gps(): MapLocationResult.Found {
        val now = SystemClock.elapsedRealtimeNanos()
        return MapLocationResult.Found(MapLocationFix(Wgs84Coordinate(30.0, 120.0), 8f, false), now,
            MapLocationObservation(LocationManager.GPS_PROVIDER, now, 1L, null, null))
    }
    @After fun cleanup() { store.clear(); idle() }

    @Test fun localWithoutKeyConsentOrSurfaceOnlySubscribesAfterExplicitLocate() {
        val vm = model()
        vm.retryInitialization(); vm.onSurfaceReady()
        assertFalse(canInitializeMapSdk(vm.state))
        assertFalse(vm.state.mapReady); assertFalse(vm.state.surfaceReady)
        assertEquals(0, source.callbacks.size)
        assertFalse(vm.requestCurrentLocation())
        assertEquals(1, source.callbacks.size)
        source.callbacks.last()(gps()); idle()
        assertNotNull(vm.state.navigationSnapshot.fix)
    }

    @Test fun localDoesNotInitializeEvenWithOnlineCredentials() {
        val vm = model(MapScreenState(localNavigationMode = true, hasKey = true, consentAccepted = true))
        vm.retryInitialization(); vm.onSurfaceReady()
        assertFalse(vm.state.mapReady); assertFalse(vm.state.mapInitializing)
        assertEquals(0, source.callbacks.size)
    }

    @Test fun explicitOnlineRetryLeavesLocalFallbackWithoutStartingGps() {
        var attempts = 0
        val vm = model(MapScreenState(localNavigationMode = true, hasKey = true, consentAccepted = true, sdkError = true)) {
            attempts++; throw IllegalStateException("FORCED_SDK_INITIALIZATION_FAILURE")
        }
        vm.retryOnlineMap()
        assertEquals(1, attempts)
        assertTrue(vm.state.sdkError); assertTrue(vm.state.localNavigationMode)
        assertFalse(vm.state.mapReady); assertFalse(vm.state.mapInitializing)
        assertFalse(vm.state.surfaceReady)
        assertEquals(0, source.callbacks.size)
        advance(); assertEquals(0, source.callbacks.size)
        assertFalse(vm.requestCurrentLocation())
        assertEquals(1, source.callbacks.size)
        source.callbacks.last()(gps()); idle()
        assertNotNull(vm.state.navigationSnapshot.fix)
    }

    @Test fun forcedInitialFailureFallsBackThroughScreenModeAndAllowsExplicitLocate() {
        var attempts = 0
        val vm = model(MapScreenState(hasKey = true, consentAccepted = true)) {
            attempts++; throw IllegalStateException("FORCED_SDK_INITIALIZATION_FAILURE")
        }
        assertEquals(1, attempts); assertTrue(vm.state.sdkError)
        assertTrue(shouldUseLocalNavigationMode(vm.state, false))
        vm.setLocalNavigationMode(shouldUseLocalNavigationMode(vm.state, false))
        assertTrue(vm.state.localNavigationMode)
        assertEquals(0, source.callbacks.size)
        vm.requestCurrentLocation(); source.callbacks.last()(gps()); idle()
        assertNotNull(vm.state.navigationSnapshot.fix)
    }

    @Test fun retryWithoutKeyOrConsentNeverInvokesSdkOrStartsGps() {
        var attempts = 0
        for (initial in listOf(MapScreenState(localNavigationMode = true, consentAccepted = true),
            MapScreenState(localNavigationMode = true, hasKey = true))) {
            store.clear()
            val vm = model(initial) { attempts++ }
            vm.retryOnlineMap(); vm.retryInitialization()
            assertEquals(initial, vm.state)
            assertTrue(vm.state.localNavigationMode)
            assertEquals(0, attempts); assertEquals(0, source.callbacks.size)
        }
    }

    @Test fun failedRetryRejectsQueuedOldFollowCallbackAndDoesNotReviveFollowing() {
        val vm = model(MapScreenState(localNavigationMode = true, hasKey = true,
            consentAccepted = true, sdkError = true, routeAvailable = true)) {
            throw IllegalStateException("FORCED_SDK_INITIALIZATION_FAILURE")
        }
        installIndex(vm); vm.startRouteFollowing()
        val session = vm.state.routeFollowingSessionId
        val old = source.callbacks.last()
        old(gps()) // posted but not yet published
        vm.retryOnlineMap(); idle(); old(gps()); idle(); advance()
        assertTrue(vm.state.localNavigationMode); assertTrue(vm.state.sdkError)
        assertFalse(vm.state.routeFollowingEnabled); assertNull(vm.state.routeFollowingSnapshot)
        assertNull(vm.state.locationFix); assertEquals(session, vm.state.routeFollowingSessionId)
        assertEquals(1, source.callbacks.size)
        vm.requestCurrentLocation(); old(gps()); idle()
        assertTrue(vm.state.locating); assertNull(vm.state.locationFix)
        source.callbacks.last()(gps()); idle()
        assertNotNull(vm.state.navigationSnapshot.fix)
        advance(); assertEquals(2, source.callbacks.size)
        assertFalse(vm.state.routeFollowingEnabled)
    }

    @Test fun failedRetryCancelsAlreadyScheduledFollowPolling() {
        val vm = model(MapScreenState(localNavigationMode = true, hasKey = true,
            consentAccepted = true, routeAvailable = true)) {
            throw IllegalStateException("FORCED_SDK_INITIALIZATION_FAILURE")
        }
        installIndex(vm); vm.startRouteFollowing()
        source.callbacks.last()(gps()); idle()
        assertNotNull(vm.state.routeFollowingSnapshot)
        vm.retryOnlineMap(); advance()
        assertTrue(vm.state.localNavigationMode); assertTrue(vm.state.sdkError)
        assertFalse(vm.state.routeFollowingEnabled); assertNull(vm.state.locationFix)
        assertEquals(1, source.callbacks.size)
    }

    @Test fun successfulRetryThenSurfaceFailureRebindsLocalWithoutRevivingOldFollow() {
        var attempts = 0
        val vm = model(MapScreenState(localNavigationMode = true, hasKey = true,
            consentAccepted = true, sdkError = true, routeAvailable = true)) { attempts++ }
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.currentState = Lifecycle.State.RESUMED
        var binding = MapPageLifecycleBinding(vm, owner)
        try {
            installIndex(vm); vm.startRouteFollowing()
            val old = source.callbacks.last()
            source.callbacks.last()(gps()); idle() // schedule old session's next poll
            vm.retryOnlineMap()
            assertEquals(1, attempts); assertTrue(vm.state.mapReady)
            assertFalse(vm.state.localNavigationMode); assertFalse(vm.state.sdkError)
            assertFalse(shouldUseLocalNavigationMode(vm.state, false))
            // MapScreen DisposableEffect disposes the old binding on a mode change.
            binding.close(); vm.setLocalNavigationMode(false)
            binding = MapPageLifecycleBinding(vm, owner)
            vm.requestCurrentLocation(); assertEquals(1, source.callbacks.size)
            assertFalse(vm.state.surfaceReady); assertFalse(vm.state.locating)
            vm.onSurfaceReady(); vm.requestCurrentLocation()
            val online = source.callbacks.last()
            online(gps()) // queue online publication immediately before surface failure
            vm.onSurfaceFailure("FORCED_ASYNC_SURFACE_FAILURE")
            assertTrue(vm.state.sdkError); assertFalse(vm.state.mapReady)
            assertTrue(shouldUseLocalNavigationMode(vm.state, false))
            binding.close(); vm.setLocalNavigationMode(true)
            binding = MapPageLifecycleBinding(vm, owner)
            old(gps()); online(gps()); idle(); advance()
            assertEquals(1, attempts); assertEquals(2, source.callbacks.size)
            assertTrue(vm.state.localNavigationMode); assertFalse(vm.state.surfaceReady)
            assertFalse(vm.state.routeFollowingEnabled); assertNull(vm.state.routeFollowingSnapshot)
            assertNull(vm.state.locationFix)
            assertFalse(vm.requestCurrentLocation()); assertEquals(3, source.callbacks.size)
            val cancels = source.cancels
            vm.onSurfaceHidden(); vm.onSurfaceReady(); vm.onSurfaceFailure("LATE_SURFACE_FAILURE")
            assertEquals(cancels, source.cancels); assertTrue(vm.state.locating)
            source.callbacks.last()(gps()); idle()
            assertNotNull(vm.state.navigationSnapshot.fix)
            advance(); assertEquals(3, source.callbacks.size)
            assertFalse(vm.state.routeFollowingEnabled)
        } finally { binding.close() }
    }

    @Test fun onlineStillRequiresEveryOriginalGate() {
        for (state in listOf(MapScreenState(), MapScreenState(hasKey = true),
            MapScreenState(hasKey = true, consentAccepted = true, sdkError = true),
            MapScreenState(hasKey = true, consentAccepted = true, mapReady = true))) {
            store.clear()
            val vm = model(state)
            vm.requestCurrentLocation()
            assertEquals(0, source.callbacks.size)
        }
        val vm = model(MapScreenState(hasKey = true, consentAccepted = true, mapReady = true))
        vm.onSurfaceReady(); vm.requestCurrentLocation()
        assertEquals(1, source.callbacks.size)
    }

    @Test fun lateOnlineSurfaceCallbacksCannotCancelOrPublishIntoLocalRequest() {
        val vm = model(MapScreenState(hasKey = true, consentAccepted = true, mapReady = true))
        vm.onSurfaceReady(); vm.requestCurrentLocation()
        val old = source.callbacks.last()
        vm.setLocalNavigationMode(true); vm.requestCurrentLocation()
        val cancels = source.cancels
        vm.onSurfaceHidden(); vm.onSurfaceReady(); vm.onSurfaceFailure("late SDK failure")
        assertEquals(cancels, source.cancels)
        assertTrue(vm.state.locating); assertFalse(vm.state.surfaceReady)
        old(gps()); idle(); assertNull(vm.state.locationFix)
        source.callbacks.last()(gps()); idle(); assertNotNull(vm.state.locationFix)
    }

    @Test fun modeSwitchClearsPendingPermissionAndDoesNotResumeIt() {
        val vm = model()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(vm.requestCurrentLocation())
        vm.onMapForeground(false); vm.onLocationPermissionResult()
        vm.setLocalNavigationMode(false); vm.setLocalNavigationMode(true)
        source.permission = MapLocationAccess(true, true, true)
        vm.onMapForeground(true); vm.onLocationPermissionResult()
        assertFalse(vm.state.awaitingLocationPermission)
        assertFalse(vm.state.locating); assertEquals(0, source.callbacks.size)
    }

    @Test fun localFollowUsesExistingIndexAndLateSurfaceReleaseKeepsItRunning() {
        val vm = model(MapScreenState(localNavigationMode = true, routeAvailable = true))
        installIndex(vm)
        assertEquals(0, source.callbacks.size)
        vm.startRouteFollowing()
        assertTrue(vm.state.routeFollowingEnabled); assertEquals(1, source.callbacks.size)
        vm.onSurfaceHidden()
        source.callbacks.last()(gps()); idle()
        assertNotNull(vm.state.routeFollowingSnapshot)
        advance(); assertEquals(2, source.callbacks.size)
    }

    @Test fun modeHideBackgroundWithdrawalAndPermissionLossRejectQueuedFollowAndNeverRevive() {
        val actions = listOf<(MapViewModel) -> Unit>(
            { it.setLocalNavigationMode(false); it.setLocalNavigationMode(true) },
            { it.onMapHidden() }, { it.onMapForeground(false) }, { it.withdrawConsent() },
            { source.permission = MapLocationAccess(false, false, true) })
        for (action in actions) {
            store.clear(); source.callbacks.clear(); source.permission = MapLocationAccess(true, true, true)
            val vm = model(MapScreenState(localNavigationMode = true, routeAvailable = true))
            installIndex(vm); vm.startRouteFollowing()
            source.callbacks.last()(gps()) // queue before invalidation
            action(vm); idle()
            assertFalse(vm.state.routeFollowingEnabled); assertNull(vm.state.locationFix)
            source.permission = MapLocationAccess(true, true, true)
            vm.onMapVisible(); vm.onMapForeground(true); advance()
            assertFalse(vm.state.routeFollowingEnabled); assertEquals(1, source.callbacks.size)
        }
    }

    private fun installIndex(vm: MapViewModel) {
        val points = (0..2).map { i -> com.example.shanji.dev.domain.track.TrackPoint(i, 0, 0, i,
            Wgs84Coordinate(30.0, 120.0 + i * .00001), null,
            com.example.shanji.dev.domain.track.SourceStatus.SOURCE_MISSING, null, null,
            com.example.shanji.dev.domain.track.SourceStatus.SOURCE_MISSING) }
        val track = com.example.shanji.dev.domain.track.Track("a".repeat(64), "route.gpx",
            listOf(com.example.shanji.dev.domain.track.TrackSegment(0, 0, 0, points)), 1, emptySet())
        MapViewModel::class.java.getDeclaredField("routeIndex").apply { isAccessible = true }
            .set(vm, RouteFollowingIndex.fromTrack(track))
    }
    private class Source : MapLocationSource {
        var permission = MapLocationAccess(true, true, true)
        var cancels = 0
        val callbacks = mutableListOf<(MapLocationResult) -> Unit>()
        override fun access() = permission
        override fun request(callback: (MapLocationResult) -> Unit) { callbacks += callback }
        override fun cancel() { cancels++ }
    }
}
