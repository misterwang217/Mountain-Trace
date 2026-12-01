package com.example.shanji.dev.ui

import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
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

/** Actual LifecycleRegistry dispatch reaches the binding used by MapScreen; SDK capability is fake. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapPageLifecycleTest {
    private val source = FakeSource()
    private val store = ViewModelStore()
    private val owner = Owner()
    private val model = MapViewModel(RuntimeEnvironment.getApplication(), source,
        MapScreenState(hasKey = true, consentAccepted = true, mapReady = true)).also { store.put("map", it) }
    private val binding = MapPageLifecycleBinding(model, owner)
    private val fix = MapLocationFix(Wgs84Coordinate(30.0, 120.0), 8f, false)
    private fun event(event: Lifecycle.Event) = owner.registry.handleLifecycleEvent(event)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun resume() {
        event(Lifecycle.Event.ON_CREATE); event(Lifecycle.Event.ON_START); event(Lifecycle.Event.ON_RESUME)
        model.onSurfaceReady()
    }
    @After fun cleanup() { binding.close(); store.clear(); idle() }

    @Test fun pausedPermissionResultWaitsForRealResumeBeforeOneRequest() {
        resume()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(model.requestCurrentLocation())
        event(Lifecycle.Event.ON_PAUSE)
        source.permission = MapLocationAccess(false, true, true)
        model.onLocationPermissionResult()
        assertEquals(0, source.callbacks.size)
        event(Lifecycle.Event.ON_RESUME)
        assertEquals(1, source.callbacks.size)
        source.callbacks.single()(MapLocationResult.Found(fix.copy(approximate = true), android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertTrue(model.state.locationFix!!.approximate)
        assertFalse(model.state.locating)
    }

    @Test fun resumedBeforePermissionResultStillRequiresThatExplicitResult() {
        resume()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(model.requestCurrentLocation())
        event(Lifecycle.Event.ON_PAUSE); event(Lifecycle.Event.ON_RESUME)
        assertEquals(0, source.callbacks.size)
        source.permission = MapLocationAccess(true, true, true)
        model.onLocationPermissionResult()
        assertEquals(1, source.callbacks.size)
        model.onLocationPermissionResult()
        assertEquals(1, source.callbacks.size)
    }

    @Test fun actualBackgroundEventsCancelAndDoNotRestartOnReturn() {
        resume()
        model.requestCurrentLocation()
        val old = source.callbacks.single()
        event(Lifecycle.Event.ON_PAUSE); event(Lifecycle.Event.ON_STOP)
        assertTrue(source.cancels > 0)
        val stopped = model.state
        old(MapLocationResult.Found(fix, android.os.SystemClock.elapsedRealtimeNanos()))
        idle()
        assertSame(stopped, model.state)
        event(Lifecycle.Event.ON_START); event(Lifecycle.Event.ON_RESUME)
        assertEquals(1, source.callbacks.size)
        assertFalse(model.state.locating)
        assertNull(model.state.locationFix)
    }

    @Test fun leavingPageRemovesObserverAndInvalidatesPendingPermissionCompletion() {
        resume()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(model.requestCurrentLocation())
        event(Lifecycle.Event.ON_PAUSE)
        assertEquals(1, owner.registry.observerCount)
        binding.close()
        assertEquals(0, owner.registry.observerCount)
        val hidden = model.state
        source.permission = MapLocationAccess(true, true, true)
        model.onLocationPermissionResult()
        event(Lifecycle.Event.ON_RESUME)
        assertSame(hidden, model.state)
        assertEquals(0, source.callbacks.size)
    }

    @Test fun ownerDestroyClosesBindingBeforeLatePermissionReceipt() {
        resume()
        source.permission = MapLocationAccess(false, false, true)
        assertTrue(model.requestCurrentLocation())
        event(Lifecycle.Event.ON_PAUSE); event(Lifecycle.Event.ON_STOP); event(Lifecycle.Event.ON_DESTROY)
        assertEquals(0, owner.registry.observerCount)
        assertFalse(model.state.awaitingLocationPermission)
        source.permission = MapLocationAccess(true, true, true)
        model.onLocationPermissionResult()
        assertEquals(0, source.callbacks.size)
    }

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private class FakeSource : MapLocationSource {
        var permission = MapLocationAccess(true, true, true)
        var cancels = 0
        val callbacks = mutableListOf<(MapLocationResult) -> Unit>()
        override fun access() = permission
        override fun request(callback: (MapLocationResult) -> Unit) { callbacks += callback }
        override fun cancel() { cancels++ }
    }
}
