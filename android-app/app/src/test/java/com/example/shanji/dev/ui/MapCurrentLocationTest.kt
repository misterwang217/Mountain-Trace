package com.example.shanji.dev.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.ui.map.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

/** SDK capability is simulated; all location state transitions use the actual VM/main queue. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapCurrentLocationTest {
    @Test fun invalidObservationTimesCannotPublishOrMoveCamera() {
        for (observedAt in listOf(-1L, android.os.SystemClock.elapsedRealtimeNanos() + 1_000_000_000L)) {
            val vm = model()
            vm.requestCurrentLocation()
            source.requests.last()(MapLocationResult.Found(fix, observedAt))
            idle()
            assertNull(vm.state.locationFix)
            assertFalse(vm.state.locating)
            assertEquals(0L, vm.state.locationRequestId)
            assertTrue(vm.state.locationMessage!!.contains("过期"))
        }
    }
    @Test fun freshPositionExpiresThirtySecondsAfterObservationWithoutAnotherLocationRequest() {
        val vm = model()
        vm.requestCurrentLocation()
        source.requests.single()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertNotNull(vm.state.locationFix)
        assertTrue(vm.state.locationMessage!!.contains("非持续更新"))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(29))
        assertNotNull(vm.state.locationFix)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertNull(vm.state.locationFix)
        assertTrue(vm.state.locationMessage!!.contains("过期"))
        assertEquals(1, source.requests.size)
    }

    @Test fun deliveryDelayConsumesMarkerLifetimeInsteadOfStartingANewThirtySeconds() {
        val vm = model()
        vm.requestCurrentLocation()
        val observed = android.os.SystemClock.elapsedRealtimeNanos()
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(8))
        source.requests.single()(MapLocationResult.Found(fix, observed))
        idle()
        assertSame(fix, vm.state.locationFix)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(21))
        assertSame(fix, vm.state.locationFix)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertNull(vm.state.locationFix)
        assertTrue(vm.state.locationMessage!!.contains("过期"))
        assertEquals(1, source.requests.size)
    }

    @Test fun observationDeliveryAndPageQueueDelayShareTheOriginalExpiryDeadline() {
        val vm = model()
        vm.requestCurrentLocation()
        val observed = android.os.SystemClock.elapsedRealtimeNanos()
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
        source.requests.single()(MapLocationResult.Found(fix, observed))
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(5))
        idle()
        assertSame(fix, vm.state.locationFix)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(22))
        assertSame(fix, vm.state.locationFix)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertNull(vm.state.locationFix)
        assertEquals(1, source.requests.size)
    }

    @Test fun tenSecondPublicationBoundaryIsRetainedAndOnlyTwentySecondsOfMarkerLifetimeRemain() {
        val vm = model()
        vm.requestCurrentLocation()
        val observed = android.os.SystemClock.elapsedRealtimeNanos()
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(10))
        source.requests.single()(MapLocationResult.Found(fix, observed))
        idle()
        assertSame(fix, vm.state.locationFix)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(19))
        assertSame(fix, vm.state.locationFix)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertNull(vm.state.locationFix)
        assertEquals(1, source.requests.size)
    }

    @Test fun newResultIsNotClearedByPreviousResultsDeadline() {
        val vm = model()
        vm.requestCurrentLocation()
        source.requests.last()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
        vm.requestCurrentLocation()
        source.requests.last()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
        assertSame(fix, vm.state.locationFix)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
        assertNull(vm.state.locationFix)
        assertEquals(2, source.requests.size)
    }

    @Test fun routeSwitchKeepsDeadlineWithoutChangingRouteAtExpiry() {
        val vm = model()
        vm.requestCurrentLocation()
        val observed = android.os.SystemClock.elapsedRealtimeNanos()
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(8))
        source.requests.last()(MapLocationResult.Found(fix, observed))
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
        vm.onTrackSourceChanged()
        val routeId = vm.state.routeCameraRequestId
        val locationId = vm.state.locationRequestId
        assertSame(fix, vm.state.locationFix)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertNull(vm.state.locationFix)
        assertEquals(routeId, vm.state.routeCameraRequestId)
        assertEquals(locationId, vm.state.locationRequestId)
    }

    @Test fun cancelHideAndClearRemoveDeadlineWithoutLateStateChanges() {
        for (action in listOf<(MapViewModel) -> Unit>({ it.cancelCurrentLocation() },
            { it.onMapForeground(false) }, { it.onMapHidden() }, { store.clear() })) {
            val vm = model()
            vm.requestCurrentLocation()
            source.requests.last()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
            idle()
            action(vm)
            val after = vm.state
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(31))
            assertSame(after, vm.state)
        }
    }

    @Test fun permissionAndDisabledLocationMessagesAreNotReplacedByOldExpiry() {
        val vm = model()
        vm.requestCurrentLocation()
        source.requests.last()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(vm.requestCurrentLocation())
        val permission = vm.state
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(31))
        assertSame(permission, vm.state)
        assertNull(vm.state.locationFix)
        source.permission = MapLocationAccess(true, true, true)
        vm.onLocationPermissionResult()
        source.requests.last()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        source.permission = MapLocationAccess(true, true, false)
        vm.requestCurrentLocation()
        val disabled = vm.state
        assertTrue(disabled.locationMessage!!.contains("打开系统定位"))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(31))
        assertSame(disabled, vm.state)
        assertNull(vm.state.locationFix)
    }
    private val store = ViewModelStore()
    private val source = FakeSource()
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private fun model(initial: MapScreenState = MapScreenState(hasKey = true, consentAccepted = true, mapReady = true), surface: Boolean = true): MapViewModel =
        MapViewModel(app, source, initial).also {
            store.put("map", it)
            it.onMapVisible()
            it.onMapForeground(true)
            if (surface) it.onSurfaceReady()
        }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private val fix = MapLocationFix(Wgs84Coordinate(30.0, 120.0), 8f, false)
    @After fun cleanup() { store.clear(); idle() }

    @Test fun absentKeyAndSurfaceNeverStartLocationOrAskPermission() {
        val vm = model(MapScreenState(hasKey = false, consentAccepted = true, mapReady = true))
        assertFalse(vm.requestCurrentLocation())
        assertEquals(0, source.requests.size)
        assertFalse(vm.state.awaitingLocationPermission)
        vm.onMapHidden()
        assertFalse(vm.requestCurrentLocation())
        assertEquals(0, source.requests.size)
        val unconsented = model(MapScreenState(hasKey = true, consentAccepted = false, mapReady = true))
        assertFalse(unconsented.requestCurrentLocation())
        assertFalse(unconsented.state.surfaceReady)
        assertEquals(0, source.requests.size)
    }

    @Test fun permissionDialogPauseResultResumeCompletesOriginalExplicitClickOnly() {
        val vm = model()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(vm.requestCurrentLocation())
        vm.onMapForeground(false)
        source.permission = MapLocationAccess(false, true, true)
        vm.onLocationPermissionResult()
        assertEquals(0, source.requests.size)
        vm.onMapForeground(true)
        assertEquals(1, source.requests.size)
        assertTrue(vm.state.locating)
        vm.onMapForeground(true)
        assertEquals(1, source.requests.size)
        source.requests[0](MapLocationResult.Found(fix.copy(approximate = true), android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertTrue(vm.state.locationMessage!!.contains("大致"))
        assertFalse(vm.state.locating)
    }

    @Test fun permissionResultCannotFollowUserToAnotherPage() {
        val vm = model()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(vm.requestCurrentLocation())
        vm.onMapForeground(false)
        vm.onMapHidden()
        source.permission = MapLocationAccess(true, true, true)
        vm.onLocationPermissionResult()
        vm.onMapVisible()
        vm.onMapForeground(true)
        vm.onSurfaceReady()
        assertEquals(0, source.requests.size)
        assertFalse(vm.state.awaitingLocationPermission)
    }

    @Test fun actualSurfaceReadinessAndConsentAreRequiredBeforeExplicitRequest() {
        val vm = model(surface = false)
        assertFalse(vm.requestCurrentLocation())
        assertEquals(0, source.requests.size)
        vm.onSurfaceReady()
        vm.requestCurrentLocation()
        assertEquals(1, source.requests.size)
        vm.withdrawConsent()
        val withdrawn = vm.state
        source.requests.single()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertSame(withdrawn, vm.state)
        assertNull(vm.state.locationFix)
        assertFalse(vm.state.surfaceReady)
        assertFalse(vm.requestCurrentLocation())
        assertEquals(1, source.requests.size)
    }

    @Test fun resumeBeforePermissionResultStillWaitsForTheExplicitGrant() {
        val vm = model()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(vm.requestCurrentLocation())
        vm.onMapForeground(false)
        vm.onMapForeground(true)
        assertEquals(0, source.requests.size)
        source.permission = MapLocationAccess(true, true, true)
        vm.onLocationPermissionResult()
        assertEquals(1, source.requests.size)
        assertTrue(vm.state.locating)
        vm.onLocationPermissionResult()
        assertEquals(1, source.requests.size)
    }

    @Test fun denialAndDisabledLocationEndWaitingWithoutChangingTrack() {
        val vm = model()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(vm.requestCurrentLocation())
        vm.onLocationPermissionResult()
        assertFalse(vm.state.locating)
        assertTrue(vm.state.locationMessage!!.contains("未允许"))
        source.permission = MapLocationAccess(true, true, false)
        vm.requestCurrentLocation()
        assertTrue(vm.state.locationMessage!!.contains("系统定位"))
        assertEquals(0, source.requests.size)
        assertNull(vm.state.selectedActivityId)
    }

    @Test fun backgroundCancelsActualRequestAndResumeDoesNotRestartIt() {
        val vm = model()
        vm.requestCurrentLocation()
        val old = source.requests.single()
        vm.onMapForeground(false)
        val stopped = vm.state
        old(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertSame(stopped, vm.state)
        vm.onMapForeground(true)
        assertEquals(1, source.requests.size)
        assertFalse(vm.state.locating)
        assertNull(vm.state.locationFix)
    }

    @Test fun queuedOldFixAndFailureDoNotFinishNewRequestAndSamePointGetsNewIntent() {
        val vm = model()
        vm.requestCurrentLocation()
        vm.requestCurrentLocation()
        assertEquals(1, source.requests.size)
        val old = source.requests[0]
        old(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        vm.cancelCurrentLocation()
        vm.requestCurrentLocation()
        val loading = vm.state
        old(MapLocationResult.Failed("old failure"))
        idle()
        assertSame(loading, vm.state)
        source.requests[1](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        val firstId = vm.state.locationRequestId
        assertEquals(fix, vm.state.locationFix)
        source.requests[1](MapLocationResult.Failed("duplicate result"))
        idle()
        assertEquals(fix, vm.state.locationFix)
        vm.requestCurrentLocation()
        source.requests[2](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertTrue(vm.state.locationRequestId > firstId)
    }

    @Test fun permissionWithdrawalBeforePostedFixAndSurfaceFailureInvalidateLocation() {
        val vm = model()
        vm.requestCurrentLocation()
        source.requests[0](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        source.permission = MapLocationAccess(false, false, true)
        idle()
        assertNull(vm.state.locationFix)
        assertFalse(vm.state.locating)
        source.permission = MapLocationAccess(true, true, true)
        vm.requestCurrentLocation()
        vm.onSurfaceFailure("test")
        val failed = vm.state
        source.requests[1](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertSame(failed, vm.state)
        assertFalse(vm.state.surfaceReady)
    }

    @Test fun closeRejectsPermissionAndQueuedFixWithoutDeadStateChanges() {
        val vm = model()
        vm.requestCurrentLocation()
        val before = vm.state
        source.requests[0](MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        store.clear()
        vm.onSurfaceReady()
        vm.onMapForeground(true)
        vm.onLocationPermissionResult()
        vm.requestCurrentLocation()
        idle()
        assertSame(before, vm.state)
    }

    @Test fun explicitRouteIntentKeepsSuccessfulPositionAndUsesTheSharedIntentClock() {
        val vm = model()
        vm.requestCurrentLocation()
        source.requests.single()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        val positionId = vm.state.locationRequestId
        vm.selectActivity(null)
        assertSame(fix, vm.state.locationFix)
        assertTrue(vm.state.routeCameraRequestId > positionId)
        val selectedId = vm.state.routeCameraRequestId
        vm.selectActivity(null)
        assertTrue(vm.state.routeCameraRequestId > selectedId)
        vm.requestCurrentLocation()
        source.requests.last()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertTrue(vm.state.locationRequestId > vm.state.routeCameraRequestId)
    }

    @Test fun explicitSourceSwitchCancelsPendingLocationAndRejectsItsPostedFix() {
        val vm = model()
        vm.requestCurrentLocation()
        source.requests.single()(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        vm.onTrackSourceChanged()
        val switched = vm.state
        idle()
        assertSame(switched, vm.state)
        assertFalse(vm.state.locating)
        assertNull(vm.state.locationFix)
        assertTrue(vm.state.routeCameraRequestId > 0)
        val sourceId = vm.state.routeCameraRequestId
        // Current recording presentation is a pure projection, not a new user camera intent.
        mapStateForCurrentRecording(vm.state, RecordUiState())
        assertEquals(sourceId, vm.state.routeCameraRequestId)
    }

    private class FakeSource : MapLocationSource {
        var permission = MapLocationAccess(true, true, true)
        val requests = mutableListOf<(MapLocationResult) -> Unit>()
        override fun access() = permission
        override fun request(callback: (MapLocationResult) -> Unit) { requests += callback }
        override fun cancel() = Unit
    }
}
