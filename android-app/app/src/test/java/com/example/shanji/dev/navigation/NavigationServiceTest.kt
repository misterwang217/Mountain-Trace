package com.example.shanji.dev.navigation

import android.app.Service
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import com.example.shanji.dev.ui.map.MapLocationSource
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

class TestNavigationService : NavigationLocationService() {
    internal val fake=NavigationFakeSource()
    var failReference=false
    internal override fun createLocationSource():MapLocationSource=fake
    internal override fun readReference(plan:NavigationPlan):RouteFollowingIndex {
        if(failReference)error("TEST_REFERENCE_REJECTED")
        return RouteFollowingIndex.fromTrack(navigationTestTrack())
    }
}
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],manifest=Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class NavigationServiceTest {
    private var controller:ServiceController<TestNavigationService>?=null
    private fun service():TestNavigationService {
        BackgroundNavigation.state=BackgroundNavigationState()
        return Robolectric.buildService(TestNavigationService::class.java).create().also{controller=it}.get()
    }
    private fun start(s:TestNavigationService, id:String="test-session") {
        val plan=navigationTestPlan().copy(id=id);BackgroundNavigation.offer(plan)
        assertEquals(Service.START_NOT_STICKY,s.onStartCommand(Intent().setAction(NAV_START).putExtra(NAV_SESSION,id),0,1))
        val executor=NavigationLocationService::class.java.getDeclaredField("loader").apply{isAccessible=true}.get(s) as ExecutorService
        executor.submit{}.get(20,TimeUnit.SECONDS);shadowOf(Looper.getMainLooper()).idle()
    }
    @After fun cleanup() {
        controller?.destroy();BackgroundNavigation.state=BackgroundNavigationState()
    }
    @Test fun nullRestartAndUnclaimedStartNeverRequestLocation() {
        val s=service()
        assertEquals(Service.START_NOT_STICKY,s.onStartCommand(null,0,1))
        s.onStartCommand(Intent().setAction(NAV_START).putExtra(NAV_SESSION,"missing"),0,2)
        assertTrue(s.fake.callbacks.isEmpty());assertFalse(BackgroundNavigation.state.active)
        assertTrue(shadowOf(s).isStoppedBySelf)
    }
    @Test fun notificationCommandsAreSessionBoundAndStopReleasesResources() {
        val s=service();start(s)
        assertTrue(BackgroundNavigation.state.active);assertEquals(1,s.fake.callbacks.size)
        val lock=NavigationLocationService::class.java.getDeclaredField("wake").apply{isAccessible=true}.get(s) as PowerManager.WakeLock
        assertTrue(lock.isHeld)
        s.onStartCommand(Intent().setAction(NAV_STOP).putExtra(NAV_SESSION,"older-session"),0,2)
        assertTrue(BackgroundNavigation.state.active)
        s.onStartCommand(Intent().setAction(NAV_MUTE).putExtra(NAV_SESSION,"test-session"),0,3)
        assertFalse(BackgroundNavigation.state.alerts)
        val old=s.fake.callbacks.last()
        s.onStartCommand(Intent().setAction(NAV_STOP).putExtra(NAV_SESSION,"test-session"),0,4)
        assertFalse(BackgroundNavigation.state.active);assertFalse(lock.isHeld);assertFalse(s.fake.inFlight)
        old(s.fake.found());shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(40))
        assertEquals(1,s.fake.callbacks.size);assertNull(BackgroundNavigation.state.navigation.fix)
    }
    @Test fun failedReferenceDoesNotRegisterGpsAndCleansForegroundSession() {
        val s=service();s.failReference=true;start(s)
        assertFalse(BackgroundNavigation.state.active);assertTrue(s.fake.callbacks.isEmpty())
        assertTrue(shadowOf(s).isStoppedBySelf)
    }
    @Test fun destroyDoesNotLeaveSamplingOrAutoResume() {
        val s=service();start(s);val old=s.fake.callbacks.last()
        controller!!.destroy();controller=null
        assertFalse(BackgroundNavigation.state.active);assertFalse(s.fake.inFlight)
        old(s.fake.found());shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(40))
        assertEquals(1,s.fake.callbacks.size)
    }
    @Test fun unclaimedClientLaunchTimesOutWithoutStartingGps() {
        val s=service()
        assertNull(BackgroundNavigationClient.start(s,navigationTestPlan().activity,RouteDirection.REVERSE,true))
        assertTrue(BackgroundNavigation.state.active)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertFalse(BackgroundNavigation.state.active);assertTrue(s.fake.callbacks.isEmpty())
        val id=BackgroundNavigation.state.sessionId
        assertNull(BackgroundNavigation.take(id))
    }
    @Test fun stoppingPendingLaunchPreventsLateServiceFromStartingGps() {
        val s=service()
        assertNull(BackgroundNavigationClient.start(s,navigationTestPlan().activity,RouteDirection.FORWARD,true))
        val id=BackgroundNavigation.state.sessionId
        assertTrue(BackgroundNavigation.state.active)
        BackgroundNavigationClient.command(s,NAV_STOP)
        assertFalse("Stopping must immediately cancel an unclaimed launch",BackgroundNavigation.state.active)
        // Android may still deliver the earlier start intent after the user stopped it.
        s.onStartCommand(Intent().setAction(NAV_START).putExtra(NAV_SESSION,id),0,1)
        val executor=NavigationLocationService::class.java.getDeclaredField("loader").apply{isAccessible=true}.get(s) as ExecutorService
        executor.submit{}.get(20,TimeUnit.SECONDS);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        assertTrue(s.fake.callbacks.isEmpty());assertFalse(BackgroundNavigation.state.active)
        assertNull(BackgroundNavigation.take(id))
        assertTrue(shadowOf(s).isStoppedBySelf)
    }
}
