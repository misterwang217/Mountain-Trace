package com.example.shanji.dev.ui

import android.app.Application
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import com.example.shanji.dev.navigation.*
import com.example.shanji.dev.ui.map.*
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual VM/main/executor lifecycle; fake sensor only, no SDK or device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapRouteFollowingTest {
    private val store = ViewModelStore()
    private val source = FakeSource()
    private var vm: MapViewModel? = null
    private var executor: ExecutorService? = null
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
    private fun model(reader: (SavedActivity) -> SavedTrackLoadResult = { SavedTrackLoadResult.Loaded(route()) }): MapViewModel {
        val model = MapViewModel(app, source, MapScreenState(hasKey = true, consentAccepted = true, mapReady = true), reader)
        vm = model; store.put("map", model)
        executor = MapViewModel::class.java.getDeclaredField("executor").apply { isAccessible = true }.get(model) as ExecutorService
        model.onMapVisible(); model.onMapForeground(true); model.onSurfaceReady()
        return model
    }
    private fun loaded(model: MapViewModel, activity: SavedActivity = saved("a")) {
        model.selectActivity(activity)
        executor!!.submit {}.get(20, TimeUnit.SECONDS)
        idle()
    }
    @After fun cleanup() { store.clear(); executor?.awaitTermination(20, TimeUnit.SECONDS); idle() }

    private fun route(count: Int = 3): Track {
        val points = (0 until count).map { i -> TrackPoint(i, 0, 0, i,
            Wgs84Coordinate(30.0, 120.0 + i * .00001), null, SourceStatus.SOURCE_MISSING,
            null, null, SourceStatus.SOURCE_MISSING) }
        return Track("a".repeat(64), "reference.gpx", listOf(TrackSegment(0, 0, 0, points)), 1, emptySet())
    }
    private fun saved(id: String, kind: String = "imported_original_gpx"): SavedActivity {
        val activity = ActivityRow(id, "asset-$id", "summary-$id", "2026-10-10", "source_time", "date", null,
            null, null, 0, 0)
        val asset = AssetRow("asset-$id", "key-$id", "tracks/$id.gpx", "a".repeat(64), 1, "reference.gpx", 0, 0, kind = kind)
        val summary = TrackSummary("a".repeat(64), "parser", "contract", "{}", "hash", SummaryStatus.PARTIAL, emptyMap(),
            3, 1, 1, 0.0, 0.0, emptySet())
        return SavedActivity(activity, asset, summary)
    }
    private fun recorded(id: String) = saved(id).let {
        it.copy(activity = it.activity.copy(origin = "gps_recording"),
            asset = it.asset.copy(kind = "recorded_final_gpx", sourceKind = "device_gps"))
    }
    private fun recordedProjection() = RecordedTrackProjector.project((0..30).map { i ->
        RecordedSample("00000000-0000-0000-0000-000000000501",i+1L,0,
            30.0,120.0+i*0.00001,i*5000L,i*5_000_000_000L,"gps",5.0,null,null,i*5000L)
    }, maxDisplayPoints = 4, confirmSegmentStarts = true)
    private fun gps(longitude: Double = 120.00001, latitude: Double = 30.0, observed: Long = SystemClock.elapsedRealtimeNanos(),
                    provider: String = LocationManager.GPS_PROVIDER): MapLocationResult.Found {
        val received = SystemClock.elapsedRealtimeNanos()
        return MapLocationResult.Found(MapLocationFix(Wgs84Coordinate(latitude, longitude), 8f, false), observed,
            MapLocationObservation(provider, received, source.callbacks.size.toLong(), 1f.toDouble(), null))
    }
    private fun deliver(result: MapLocationResult = gps()) {
        source.callbacks.last()(result)
        idle()
    }

    @Test fun explicitFollowWaitsForNewGpsAndRequestsNextOnlyAfterFiveSeconds() {
        val model = model(); loaded(model)
        assertTrue(model.state.routeAvailable); assertTrue(source.callbacks.isEmpty())
        model.requestCurrentLocation(); deliver()
        assertNotNull(model.state.navigationSnapshot.fix)
        model.startRouteFollowing(RouteDirection.REVERSE)
        assertTrue(model.state.routeFollowingEnabled)
        assertEquals(RouteDirection.REVERSE, model.state.routeFollowingDirection)
        assertNull(model.state.navigationSnapshot.fix)
        assertNull(model.state.routeFollowingSnapshot)
        val requests = source.callbacks.size
        advance(4000)
        assertEquals(requests, source.callbacks.size) // pending request never overlaps
        deliver()
        val original = model.state.navigationSnapshot.fix
        assertNotNull(model.state.routeFollowingSnapshot)
        assertSame(original, model.state.routeFollowingSnapshot!!.fix)
        assertFalse(model.state.locationMessage!!.contains("非持续更新"))
        advance(4999)
        assertEquals(requests, source.callbacks.size)
        advance(1)
        assertEquals(requests + 1, source.callbacks.size)
        assertTrue(model.state.locating)
        assertSame(original, model.state.navigationSnapshot.fix)
        assertEquals(0, source.overlaps)
    }

    @Test fun pollingFixUpdatesPositionWithoutCreatingAnotherCameraIntent() {
        val model = model(); loaded(model); model.startRouteFollowing(); deliver()
        val initialCameraId = model.state.locationRequestId
        val firstFix = model.state.navigationSnapshot.fix
        val steadyMessage = model.state.locationMessage
        assertTrue(initialCameraId > model.state.routeCameraRequestId)
        advance(5000)
        assertTrue(model.state.locating)
        assertEquals(steadyMessage, model.state.locationMessage)
        deliver(gps(longitude = 120.00002))
        assertNotEquals(firstFix!!.coordinateWgs84, model.state.navigationSnapshot.fix!!.coordinateWgs84)
        assertEquals(initialCameraId, model.state.locationRequestId)
        assertNotNull(model.state.routeFollowingSnapshot)
        model.requestCurrentLocation(); deliver()
        assertTrue(model.state.locationRequestId > initialCameraId)
        assertFalse(model.state.routeFollowingEnabled)
    }

    @Test fun stopCancelsLoopAndRejectsOldQueuedResult() {
        val model = model(); loaded(model); model.startRouteFollowing()
        val old = source.callbacks.last()
        old(gps()) // publication queued, stop wins before main executes
        model.stopRouteFollowing(); idle()
        assertFalse(model.state.routeFollowingEnabled)
        assertNull(model.state.routeFollowingSnapshot)
        assertNull(model.state.navigationSnapshot.fix)
        advance(31000)
        assertEquals(1, source.callbacks.size)
    }

    @Test fun hiddenBackgroundSurfaceAndConsentStopWithoutAutomaticResume() {
        val actions = listOf<(MapViewModel) -> Unit>({ it.onMapHidden() }, { it.onMapForeground(false) },
            { it.onSurfaceHidden() }, { it.withdrawConsent() })
        for (action in actions) {
            store.clear(); source.callbacks.clear(); source.inFlight = false
            val model = model(); loaded(model); model.startRouteFollowing(); deliver()
            action(model)
            assertFalse(model.state.routeFollowingEnabled)
            assertNull(model.state.routeFollowingSnapshot)
            advance(6000)
            assertEquals(1, source.callbacks.size)
            // Foreground/visibility alone never restarts explicit following.
            if (model.state.consentAccepted) {
                model.onMapVisible(); model.onMapForeground(true); model.onSurfaceReady()
                advance(6000); assertEquals(1, source.callbacks.size)
            }
        }
    }

    @Test fun approximatePermissionCannotStartFollowingOrLaunchPermissionFlow() {
        val model = model(); loaded(model)
        source.permission = MapLocationAccess(false, true, true)
        model.startRouteFollowing()
        assertFalse(model.state.routeFollowingEnabled)
        assertFalse(model.state.awaitingLocationPermission)
        assertTrue(model.state.locationMessage!!.contains("系统位置设置"))
        assertTrue(source.callbacks.isEmpty())
    }

    @Test fun failureNetworkOrUnknownSourcesStopUntilExplicitStart() {
        for (result in listOf<MapLocationResult>(MapLocationResult.Failed("no gps"),
            gps(provider = LocationManager.NETWORK_PROVIDER), MapLocationResult.Found(MapLocationFix(Wgs84Coordinate(30.0,120.0),8f,false), SystemClock.elapsedRealtimeNanos()))) {
            store.clear(); source.callbacks.clear(); source.inFlight = false
            val model = model(); loaded(model); model.startRouteFollowing()
            deliver(result)
            assertFalse(model.state.routeFollowingEnabled); assertNull(model.state.routeFollowingSnapshot)
            advance(6000); assertEquals(1, source.callbacks.size)
        }
    }

    @Test fun gpsOffAndFineRevocationStopBothPendingAndBetweenRequests() {
        val model = model(); loaded(model); model.startRouteFollowing(); deliver()
        source.gpsEnabled = false
        advance(500)
        assertFalse(model.state.routeFollowingEnabled)
        advance(6000); assertEquals(1, source.callbacks.size)
        source.gpsEnabled = true
        model.startRouteFollowing()
        source.permission = MapLocationAccess(false,true,true)
        advance(500)
        assertFalse(model.state.routeFollowingEnabled)
        assertNull(model.state.navigationSnapshot.fix)
        advance(6000); assertEquals(2, source.callbacks.size)
    }

    @Test fun staleOriginalGpsClearsPreciseRouteProgressWhileNextRequestWaits() {
        val model = model(); loaded(model); model.startRouteFollowing(); deliver()
        val original = model.state.navigationSnapshot.fix
        advance(5000)
        assertEquals(2, source.callbacks.size)
        assertSame(original, model.state.navigationSnapshot.fix)
        advance(5500)
        assertEquals(NavigationStatus.STALE, model.state.navigationSnapshot.status)
        assertEquals(RouteFollowingStatus.STALE, model.state.routeFollowingSnapshot!!.status)
        assertNull(model.state.routeFollowingSnapshot!!.progressMeters)
        assertNull(model.state.routeFollowingSnapshot!!.remainingMeters)
        assertSame(original, model.state.navigationSnapshot.fix)
    }

    @Test fun sourceChangeAndNewRouteSelectionClearEvidenceAndStopPolling() {
        val model = model(); loaded(model); model.startRouteFollowing(); deliver()
        val displayed = model.state.displayTrack
        val fix = model.state.navigationSnapshot.fix
        model.onTrackSourceChanged()
        assertFalse(model.state.routeFollowingEnabled)
        assertNull(model.state.routeFollowingSnapshot)
        assertSame(displayed,model.state.displayTrack)
        assertSame(fix,model.state.navigationSnapshot.fix)
        model.selectActivity(saved("b"))
        assertFalse(model.state.routeAvailable)
        assertNull(model.state.routeFollowingSnapshot)
        executor!!.submit {}.get(20,TimeUnit.SECONDS); idle()
        assertTrue(model.state.routeAvailable)
        assertEquals("b",model.state.selectedActivityId)
        advance(6000);assertEquals(1,source.callbacks.size)
    }

    @Test fun oldBackendLoadCannotReplaceNewRouteOrBindOldMatcher() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val model = model { activity ->
            if (activity.activity.id == "old") { entered.countDown(); assertTrue(release.await(20,TimeUnit.SECONDS)) }
            SavedTrackLoadResult.Loaded(if (activity.activity.id == "old") route(1) else route(3))
        }
        model.selectActivity(saved("old")); assertTrue(entered.await(20,TimeUnit.SECONDS))
        model.selectActivity(saved("new")); assertFalse(model.state.routeAvailable)
        release.countDown(); executor!!.submit {}.get(20,TimeUnit.SECONDS); idle()
        assertEquals("new",model.state.selectedActivityId)
        assertTrue(model.state.routeAvailable)
        model.startRouteFollowing(); deliver(); assertNotNull(model.state.routeFollowingSnapshot)
    }

    @Test fun fullOriginalRouteIndexExceedsDisplayCopyWithoutMutatingImportedData() {
        val original = route(2501); val before = original.copy(segments = original.segments.map { it.copy(points = it.points.toList()) })
        var readerThread: Thread? = null
        val saved = saved("full")
        val model = model { readerThread = Thread.currentThread(); SavedTrackLoadResult.Loaded(original) }
        loaded(model,saved)
        assertNotSame(Looper.getMainLooper().thread,readerThread)
        assertEquals(2501,model.state.displayTrack!!.sourcePointCount)
        assertTrue(model.state.displayTrack!!.displayPointCount <= 2000)
        val index = MapViewModel::class.java.getDeclaredField("routeIndex").apply { isAccessible = true }.get(model) as RouteFollowingIndex
        assertEquals(2500,index.segments.sumOf { it.edges.size })
        model.startRouteFollowing(); deliver(); model.stopRouteFollowing()
        assertEquals(before,original)
        assertEquals("gpx_import",saved.activity.origin)
        assertEquals("imported_original_gpx",saved.asset.kind)
    }

    @Test fun completedPhoneRouteFollowsOriginalResolutionWithoutChangingSavedData() {
        val activity = recorded("phone-route")
        val projection = recordedProjection()
        val original = route(31)
        val loadResult = SavedTrackLoadResult.Loaded(original, projection)
        val model = model { loadResult }
        loaded(model, activity)
        assertTrue(model.state.routeAvailable)
        assertEquals(4, model.state.displayTrack!!.displayPointCount)
        val index = MapViewModel::class.java.getDeclaredField("routeIndex").apply { isAccessible = true }.get(model) as RouteFollowingIndex
        assertEquals(30, index.segments.sumOf { it.edges.size })
        model.setLocalNavigationMode(true)
        model.startRouteFollowing(RouteDirection.REVERSE)
        deliver(gps(longitude = 120.00020))
        assertEquals(RouteFollowingStatus.MATCHED, model.state.routeFollowingSnapshot!!.status)
        advance(5000)
        deliver(gps(longitude = 120.00017))
        assertTrue(model.state.routeTraversal.confirmedMeters > 2.0)
        assertEquals(RouteDirection.REVERSE, model.state.routeFollowingDirection)
        model.stopRouteFollowing()
        assertEquals(original, loadResult.track)
        assertEquals(projection, loadResult.recordedProjection)
        assertEquals("gps_recording", activity.activity.origin)
        assertEquals(0, source.overlaps)
    }

    @Test fun phoneRouteWithoutVerifiedReferenceAndInactiveActivitiesCannotFollow() {
        val phone = recorded("phone")
        val projection = recordedProjection()
        val loadResult = SavedTrackLoadResult.Loaded(route(31), projection)
        val cases = listOf(
            phone to loadResult.copy(recordedProjection = null),
            phone to loadResult.copy(recoveryDisplayUnavailable = true),
            phone to loadResult.copy(recordedProjection = projection.copy(followingTrack = null)),
            phone.copy(asset = phone.asset.copy(sourceKind = "user_import")) to loadResult,
            phone.copy(asset = phone.asset.copy(state = "missing")) to loadResult,
            phone.copy(asset = phone.asset.copy(coordinateSystem = "GCJ02")) to loadResult,
            phone.copy(activity = phone.activity.copy(state = "recording")) to loadResult,
            phone.copy(activity = phone.activity.copy(archivedAtMs = 1)) to loadResult)
        for ((activity, result) in cases) {
            store.clear(); source.callbacks.clear(); source.inFlight = false
            val model = model { result }; loaded(model, activity)
            assertFalse(model.state.routeAvailable)
            model.startRouteFollowing()
            assertFalse(model.state.routeFollowingEnabled)
            assertTrue(source.callbacks.isEmpty())
        }
    }

    @Test fun unsupportedEmptyRecordedOrFailedReferenceClearsRouteAvailability() {
        for ((activity,result) in listOf(saved("single") to SavedTrackLoadResult.Loaded(route(1)),
            saved("recorded", "recorded_original_gpx") to SavedTrackLoadResult.Loaded(route()),
            saved("failed") to SavedTrackLoadResult.ReadFailed)) {
            store.clear(); source.callbacks.clear(); source.inFlight = false
            val model = model { result }; loaded(model,activity)
            assertFalse(model.state.routeAvailable)
            model.startRouteFollowing(); assertFalse(model.state.routeFollowingEnabled)
            assertTrue(source.callbacks.isEmpty())
        }
    }

    @Test fun tooLargeReferenceDoesNotStartFollowingButKeepsDisplayCopy() {
        val model = model { SavedTrackLoadResult.Loaded(route(RouteFollowingIndex.MAX_POINTS + 1)) }
        loaded(model)
        assertFalse(model.state.routeAvailable)
        assertNotNull(model.state.displayTrack)
        assertTrue(model.state.displayTrack!!.displayPointCount <= 2000)
        model.startRouteFollowing()
        assertFalse(model.state.routeFollowingEnabled)
        assertTrue(source.callbacks.isEmpty())
    }

    @Test fun cachedOrRepeatedFixCannotAccumulateOffRouteEvidence() {
        val model = model(); loaded(model); model.startRouteFollowing()
        val first = gps(latitude = 30.01)
        deliver(first)
        assertNotEquals(RouteFollowingStatus.OFF_ROUTE,model.state.routeFollowingSnapshot!!.status)
        advance(5000)
        deliver(first.copy(observation = first.observation!!.copy(receivedAtElapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),requestGeneration = source.callbacks.size.toLong())))
        // A repeat predating the new request is rejected, never counted as another outside point.
        assertFalse(model.state.routeFollowingEnabled)
        assertNull(model.state.routeFollowingSnapshot)
    }

    @Test fun manualOnceRequestStopsFollowingAndNeverOverlapsItsGpsRequest() {
        val model = model(); loaded(model); model.startRouteFollowing()
        val old = source.callbacks.last()
        model.requestCurrentLocation()
        assertFalse(model.state.routeFollowingEnabled)
        assertEquals(2,source.callbacks.size)
        old(gps());idle();assertTrue(model.state.locating)
        deliver();assertNotNull(model.state.locationFix)
        advance(6000);assertEquals(2,source.callbacks.size)
        assertEquals(0,source.overlaps)
    }

    @Test fun confirmedTraversalStartsAtFirstObservedStationAndSurvivesExplicitStop() {
        val model = model(); loaded(model); model.startRouteFollowing()
        deliver(gps(longitude = 120.00001))
        assertEquals(0.0, model.state.routeTraversal.confirmedMeters, 0.0)
        advance(5000); deliver(gps(longitude = 120.00002))
        assertTrue(model.state.routeTraversal.confirmedMeters > 0.0)
        val walked = model.state.routeTraversal
        val original = model.state.displayTrack
        model.stopRouteFollowing()
        assertEquals(walked, model.state.routeTraversal)
        assertEquals(original, model.state.displayTrack)
        assertFalse(model.state.routeFollowingEnabled)
    }

    @Test fun restartCreatesNewTraversalAndSelectionClearsPreviousCoverage() {
        val model = model(); loaded(model); model.startRouteFollowing(RouteDirection.REVERSE)
        val session = model.state.routeFollowingSessionId
        deliver(gps(longitude = 120.00002)); advance(5000); deliver(gps(longitude = 120.00001))
        assertTrue(model.state.routeTraversal.confirmedMeters > 0.0)
        model.startRouteFollowing(RouteDirection.REVERSE)
        assertTrue(model.state.routeFollowingSessionId > session)
        assertNull(model.state.routeTraversal.overlay)
        assertEquals(0.0, model.state.routeTraversal.confirmedMeters, 0.0)
        val stale = source.callbacks.last()
        model.selectActivity(null)
        stale(gps(longitude = 120.00002)); idle()
        assertNull(model.state.routeTraversal.overlay)
        assertFalse(model.state.routeFollowingEnabled)
    }

    @Test fun localForwardAndReverseFollowingPreserveCoverageWithoutBridgingStaleGap() {
        for (direction in listOf(RouteDirection.FORWARD, RouteDirection.REVERSE)) {
            store.clear(); executor?.awaitTermination(20, TimeUnit.SECONDS)
            source.callbacks.clear(); source.inFlight = false
            val model = model { SavedTrackLoadResult.Loaded(route(201)) }
            loaded(model); model.setLocalNavigationMode(true)
            val original = model.state.displayTrack
            model.startRouteFollowing(direction)
            val reverse = direction == RouteDirection.REVERSE
            deliver(gps(longitude = if (reverse) 120.00050 else 120.00010))
            advance(5000)
            deliver(gps(longitude = if (reverse) 120.00047 else 120.00013))
            val confirmed = model.state.routeTraversal
            assertTrue(confirmed.confirmedMeters > 2.0)
            assertEquals(1, checkNotNull(confirmed.overlay).segments.size)
            advance(10500)
            assertEquals(RouteFollowingStatus.STALE, model.state.routeFollowingSnapshot!!.status)
            assertNull(presentRouteFollowing(model.state.routeFollowingSnapshot, direction, true).progress)
            assertEquals(confirmed.overlay, model.state.routeTraversal.overlay)
            assertEquals(confirmed.confirmedMeters, model.state.routeTraversal.confirmedMeters, 0.0)
            deliver(gps(longitude = if (reverse) 120.00020 else 120.00040))
            assertEquals(RouteFollowingStatus.MATCHED, model.state.routeFollowingSnapshot!!.status)
            assertEquals(confirmed.confirmedMeters, model.state.routeTraversal.confirmedMeters, 0.0)
            advance(5000)
            deliver(gps(longitude = if (reverse) 120.00017 else 120.00043))
            val recovered = model.state.routeTraversal
            assertEquals(2, checkNotNull(recovered.overlay).segments.size)
            assertTrue(recovered.confirmedMeters > confirmed.confirmedMeters)
            assertTrue(recovered.confirmedMeters < 7.0) // Two ~3m intervals, never the missing ~26m.
            assertEquals(original, model.state.displayTrack)
            assertEquals(direction, model.state.routeFollowingDirection)
            assertNotNull(presentRouteFollowing(model.state.routeFollowingSnapshot, direction, true).progress)
            assertEquals(0, source.overlaps)
        }
    }

    @Test fun backgroundRetainsConfirmedCoverageButOldFixCannotEnterExplicitReverseRestart() {
        val model = model { SavedTrackLoadResult.Loaded(route(201)) }
        loaded(model); model.setLocalNavigationMode(true)
        model.startRouteFollowing(RouteDirection.FORWARD)
        deliver(gps(longitude = 120.00010)); advance(5000)
        deliver(gps(longitude = 120.00013))
        val coverage = model.state.routeTraversal
        val original = model.state.displayTrack
        val session = model.state.routeFollowingSessionId
        advance(5000)
        val old = source.callbacks.last()
        old(gps(longitude = 120.00016)) // Queue publication, then background before it runs.
        model.onMapForeground(false); idle()
        assertFalse(model.state.routeFollowingEnabled)
        assertEquals(coverage, model.state.routeTraversal)
        val requests = source.callbacks.size
        model.onMapForeground(true); advance(6000)
        assertEquals(requests, source.callbacks.size)
        assertFalse(model.state.routeFollowingEnabled)
        assertEquals(coverage, model.state.routeTraversal)
        model.startRouteFollowing(RouteDirection.REVERSE)
        assertTrue(model.state.routeFollowingSessionId > session)
        assertEquals(0.0, model.state.routeTraversal.confirmedMeters, 0.0)
        assertNull(model.state.routeTraversal.overlay)
        old(gps(longitude = 120.00016)); idle()
        assertNull(model.state.navigationSnapshot.fix)
        deliver(gps(longitude = 120.00050)); advance(5000)
        deliver(gps(longitude = 120.00047))
        assertEquals(RouteDirection.REVERSE, model.state.routeFollowingDirection)
        assertTrue(model.state.routeTraversal.confirmedMeters > 2.0)
        assertTrue(model.state.routeTraversal.confirmedMeters < 4.0)
        assertEquals(original, model.state.displayTrack)
        assertEquals(0, source.overlaps)
    }

    @Test fun localFollowingDepartureFeedsOneReminderAndStopsWithPage() {
        val model = model { SavedTrackLoadResult.Loaded(route(201)) }
        loaded(model)
        model.setLocalNavigationMode(true)
        model.startRouteFollowing(RouteDirection.FORWARD)
        val gate = RouteFollowingAlertGate()
        val key = "a:${model.state.routeFollowingSessionId}"
        gate.update(key, model.state.routeFollowingEnabled, model.state.routeFollowingSnapshot, true)
        val original = model.state.displayTrack
        var reminders = 0
        repeat(4) { i ->
            if (i > 0) advance(5000)
            deliver(gps(longitude = 120.001, latitude = 30.001))
            if (gate.update(key, model.state.routeFollowingEnabled, model.state.routeFollowingSnapshot, true)) reminders++
        }
        assertEquals(RouteFollowingStatus.OFF_ROUTE, model.state.routeFollowingSnapshot!!.status)
        assertEquals(1, reminders)
        assertEquals(original, model.state.displayTrack)
        val requests = source.callbacks.size
        model.onMapForeground(false)
        assertFalse(gate.update(key, model.state.routeFollowingEnabled, model.state.routeFollowingSnapshot, true))
        advance(6000)
        assertEquals(requests, source.callbacks.size)
        assertFalse(model.state.routeFollowingEnabled)
        assertEquals(0, source.overlaps)
    }

    private class FakeSource : MapLocationSource {
        var permission = MapLocationAccess(true,true,true)
        var gpsEnabled = true
        var inFlight = false
        var overlaps = 0
        val callbacks = mutableListOf<(MapLocationResult)->Unit>()
        override val diagnostics: MapLocationDiagnostics get() = MapLocationDiagnostics(callbacks.size.toLong(),gpsProviderEnabled = gpsEnabled)
        override fun access() = permission
        override fun request(callback: (MapLocationResult)->Unit) {
            if (inFlight) overlaps++
            inFlight = true; callbacks += callback
        }
        override fun cancel() { inFlight = false }
    }
}
