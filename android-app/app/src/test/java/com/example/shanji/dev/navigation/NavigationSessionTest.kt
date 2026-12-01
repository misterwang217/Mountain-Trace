package com.example.shanji.dev.navigation

import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.ui.map.*
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

internal fun navigationTestTrack(): Track {
    val points = listOf(120.0,120.002).mapIndexed { i,lon -> TrackPoint(i,0,0,i,Wgs84Coordinate(30.0,lon),null,SourceStatus.SOURCE_MISSING,null,null,SourceStatus.SOURCE_MISSING) }
    return Track("a".repeat(64),"route.gpx",listOf(TrackSegment(0,0,0,points)),1,emptySet())
}
internal fun navigationTestPlan(): NavigationPlan {
    val activity = ActivityRow("a","asset","summary","2026-10-15","source_time","date",null,null,null,0,0)
    val asset = AssetRow("asset","key","tracks/a.gpx","a".repeat(64),1,"route.gpx",0,0)
    val summary = TrackSummary("a".repeat(64),"parser","contract","{}","hash",SummaryStatus.PARTIAL,emptyMap(),2,1,1,0.0,0.0,emptySet())
    return NavigationPlan("test-session",SavedActivity(activity,asset,summary),RouteDirection.FORWARD,true)
}
internal class NavigationFakeSource : MapLocationSource {
    var permission = MapLocationAccess(true,true,true)
    var gps = true
    var inFlight = false
    var overlaps = 0
    val callbacks = mutableListOf<(MapLocationResult)->Unit>()
    override val diagnostics get() = MapLocationDiagnostics(callbacks.size.toLong(),gpsProviderEnabled = gps)
    override fun access() = permission
    override fun cancel() { inFlight = false }
    override fun request(callback: (MapLocationResult)->Unit) { if (inFlight) overlaps++; inFlight=true;callbacks+=callback }
    fun found(latitude: Double = 30.0, provider: String = LocationManager.GPS_PROVIDER, observed: Long = SystemClock.elapsedRealtimeNanos()) =
        MapLocationResult.Found(MapLocationFix(Wgs84Coordinate(latitude,120.001),5f,false),observed,
            MapLocationObservation(provider,SystemClock.elapsedRealtimeNanos(),callbacks.size.toLong(),null,null))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],manifest=Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class NavigationSessionTest {
    private val source=NavigationFakeSource()
    private lateinit var session:NavigationSession
    private lateinit var state:BackgroundNavigationState
    private var alarms=0
    private var stopped:String?=null
    private var allowed=true
    private fun advance(ms:Long)=shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun begin(alerts:Boolean=true) {
        val plan=navigationTestPlan().copy(alerts=alerts)
        session=NavigationSession(plan,RouteFollowingIndex.fromTrack(navigationTestTrack()),source,
            Handler(Looper.getMainLooper()),{state=it},{alarms++},{stopped=it;session.close()},canContinue={allowed})
        session.start();advance(0)
    }
    private fun deliver(result:MapLocationResult=source.found()) { source.callbacks.last()(result);advance(0) }
    @After fun cleanup() { if (::session.isInitialized) session.close() }

    @Test fun sessionRunsWithoutAnyPageAndConsumesOneDeparture() {
        begin()
        repeat(4) { if(it>0)advance(5000);deliver(source.found(30.001)) }
        assertTrue(state.active);assertEquals(RouteFollowingStatus.OFF_ROUTE,state.result!!.status)
        assertEquals(1,alarms);assertEquals(0,source.overlaps)
        val old=source.callbacks.last();val snapshot=state;val count=source.callbacks.size
        session.close();old(source.found());advance(40_000)
        assertEquals(snapshot,state);assertEquals(count,source.callbacks.size);assertFalse(source.inFlight)
    }
    @Test fun backgroundDepartureRepeatsOnFreshGpsAndStopsWithSession() {
        begin()
        deliver(source.found(30.001))
        for (seconds in 5..70 step 5) {
            advance(5000);deliver(source.found(30.001))
            val expected = when { seconds < 10 -> 0; seconds < 40 -> 1; seconds < 70 -> 2; else -> 3 }
            assertEquals("at $seconds",expected,alarms)
        }
        val old=source.callbacks.last()
        session.close();old(source.found(30.001));advance(40_000)
        assertEquals(3,alarms);assertFalse(source.inFlight)
    }
    @Test fun networkAndPriorRequestObservationCannotSupplyNavigation() {
        begin();deliver(source.found(provider=LocationManager.NETWORK_PROVIDER))
        assertNull(state.navigation.fix);assertEquals(RouteFollowingStatus.UNAVAILABLE,state.result!!.status)
        advance(5000)
        deliver(source.found(observed=SystemClock.elapsedRealtimeNanos()-1_000_000_000L))
        assertNull(state.navigation.fix);assertEquals(0,alarms)
        advance(5000);deliver()
        assertEquals(RouteFollowingStatus.MATCHED,state.result!!.status)
    }
    @Test fun missingGpsExpiresMarkerAndKeepsWaitingWithoutOverlappingRequests() {
        begin();deliver();advance(11_000)
        assertEquals(NavigationStatus.STALE,state.navigation.status)
        assertEquals(RouteFollowingStatus.STALE,state.result!!.status)
        advance(24_000)
        assertNull(state.navigation.fix);assertTrue(state.active)
        assertEquals(2,source.callbacks.size)
        advance(5000)
        assertEquals(3,source.callbacks.size);assertEquals(0,source.overlaps);assertEquals(0,alarms)
    }
    @Test fun permissionLossStopsAndOldCallbackCannotPublish() {
        begin();val old=source.callbacks.last()
        source.permission=MapLocationAccess(false,true,true)
        advance(1000);assertNotNull(stopped)
        val snapshot=state;old(source.found());advance(6000)
        assertEquals(snapshot,state);assertFalse(source.inFlight);assertEquals(1,source.callbacks.size)
    }
    @Test fun gpsSwitchWaitsAndRecoversWithinSameExplicitSession() {
        source.gps=false;begin();assertTrue(source.callbacks.isEmpty())
        advance(10_000);assertTrue(source.callbacks.isEmpty());assertNull(stopped)
        source.gps=true;advance(5000);deliver()
        assertEquals(RouteFollowingStatus.MATCHED,state.result!!.status);assertTrue(state.active)
    }
    @Test fun enablingSoundDoesNotReplayMutedDeparture() {
        begin(alerts=false)
        repeat(3) { if(it>0)advance(5000);deliver(source.found(30.001)) }
        assertEquals(RouteFollowingStatus.OFF_ROUTE,state.result!!.status);assertEquals(0,alarms)
        session.setAlerts(true);advance(5000);deliver(source.found(30.001));assertEquals(0,alarms)
    }
    @Test fun notificationLossEndsSessionInsteadOfRunningWithoutControls() {
        begin();allowed=false;advance(1000)
        assertNotNull(stopped);assertFalse(source.inFlight)
        advance(40_000);assertEquals(1,source.callbacks.size)
    }
}
