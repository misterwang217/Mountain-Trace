package com.example.shanji.dev.ui.map

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationManager
import android.location.LocationListener
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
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

/** Real platform listener registration/removal in Robolectric; no device or AMap SDK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapLocationControllerTest {
    private lateinit var app: Application
    private lateinit var manager: LocationManager
    private lateinit var source: MapLocationController
    private val results = mutableListOf<MapLocationResult>()
    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        manager = app.getSystemService(LocationManager::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        source = MapLocationController(app)
    }
    @After fun cleanup() { source.cancel(); shadowOf(Looper.getMainLooper()).idle() }
    private fun fix(provider: String = LocationManager.GPS_PROVIDER) = Location(provider).apply {
        latitude = 30.0; longitude = 120.0; accuracy = 8f
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }
    private fun deliver(location: Location) {
        shadowOf(manager).simulateLocation(location)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun confirmGps() { deliver(fix()); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); deliver(fix()) }
    private fun listeners() = shadowOf(manager).getRequestLocationUpdateListeners()

    @Test fun oneAccurateGpsFixTimesOutWithoutAnUnconfirmedMarker() {
        source.request(results::add)
        deliver(fix())
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun delayedPoorGpsDoesNotEraseANewerGoodCandidate() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val delayedPoor = fix().apply { accuracy = 80f }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        deliver(fix())
        deliver(delayedPoor)
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val confirmed = fix()
        deliver(confirmed)
        assertEquals(confirmed.elapsedRealtimeNanos,
            (results.single() as MapLocationResult.Found).observedAtElapsedRealtimeNanos)
        assertTrue(listeners().isEmpty())
    }

    @Test fun delayedGoodGpsAfterPoorObservationCannotCompleteRecoveryEarly() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val delayedGood = fix()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        deliver(fix().apply { accuracy = 80f })
        deliver(delayedGood)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        deliver(fix())
        assertTrue(results.isEmpty())
        assertFalse(listeners().isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        deliver(fix())
        assertTrue(results.single() is MapLocationResult.Found)
        assertTrue(listeners().isEmpty())
    }

    @Test fun cancelAndRetryCannotReuseThePreviousRequestCandidate() {
        source.request(results::add)
        deliver(fix())
        source.cancel()
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        deliver(fix())
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        deliver(fix())
        assertTrue(results.single() is MapLocationResult.Found)
        assertTrue(listeners().isEmpty())
    }

    @Test fun freshFixCompletesOnceAndRemovesItsListenerAndTimeout() {
        source.request(results::add)
        assertFalse(listeners().isEmpty())
        deliver(fix())
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val observation = fix()
        deliver(observation)
        assertEquals(1, results.size)
        assertTrue(results.single() is MapLocationResult.Found)
        assertEquals(observation.elapsedRealtimeNanos,
            (results.single() as MapLocationResult.Found).observedAtElapsedRealtimeNanos)
        assertTrue(listeners().isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertEquals(1, results.size)
    }

    @Test fun coarseNetworkArrivalDoesNotPreemptBetterGpsWithPrecisePermission() {
        source.request(results::add)
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 180f })
        assertTrue(results.isEmpty())
        assertFalse(listeners().isEmpty())
        deliver(fix().apply { accuracy = 12f })
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        deliver(fix().apply { accuracy = 12f })
        assertEquals(12f, (results.single() as MapLocationResult.Found).fix.accuracyM)
        assertTrue(listeners().isEmpty())
    }

    @Test fun timeoutRejectsUnconfirmedCandidatesAndCompletesOnlyOnce() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(24))
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 90f })
        val bestObservation = fix().apply { accuracy = 40f }
        deliver(bestObservation)
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 150f })
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
        deliver(fix())
        assertEquals(1, results.size)
    }

    @Test fun timeoutDoesNotPresentAnOldCandidateAsCurrentPosition() {
        source.request(results::add)
        deliver(fix().apply { accuracy = 50f })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun freshUnconfirmedCandidateFailsAndCancelDiscardsIt() {
        source.request(results::add)
        deliver(fix().apply { accuracy = 30f })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(25))
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 80f })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertTrue(results.single() is MapLocationResult.Failed)
        results.clear()
        source.request(results::add)
        deliver(fix().apply { accuracy = 30f })
        source.cancel()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertTrue(results.isEmpty())
        assertTrue(listeners().isEmpty())
    }

    @Test fun providerWithoutGpsKeepsImmediateNetworkPosition() {
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        source.request(results::add)
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 100f })
        assertEquals(100f, (results.single() as MapLocationResult.Found).fix.accuracyM)
        assertTrue(listeners().isEmpty())
    }

    @Test fun pendingCandidateDoesNotSurvivePermissionRevocation() {
        source.request(results::add)
        deliver(fix().apply { accuracy = 60f })
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertEquals(1, results.size)
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun gpsDisabledWhileWaitingAllowsNextLiveNetworkFix() {
        source.request(results::add)
        deliver(fix().apply { accuracy = 60f })
        assertTrue(results.isEmpty())
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 90f })
        assertEquals(90f, (results.single() as MapLocationResult.Found).fix.accuracyM)
        assertTrue(listeners().isEmpty())
    }

    @Test fun gpsInterruptionRequiresTwoObservationsAfterReenable() {
        source.request(results::add)
        deliver(fix())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(Looper.getMainLooper()).idle()
        deliver(fix())
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val resumed = fix()
        deliver(resumed)
        assertEquals(resumed.elapsedRealtimeNanos,
            (results.single() as MapLocationResult.Found).observedAtElapsedRealtimeNanos)
        assertTrue(listeners().isEmpty())
    }

    @Test fun queuedGpsCallbackWhileDisabledCannotPreemptTheNextNetworkFix() {
        source.request(results::add)
        deliver(fix())
        val active = listeners().single()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(Looper.getMainLooper()).idle()
        active.onLocationChanged(fix())
        assertTrue(results.isEmpty())
        val network = fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 90f; latitude = 30.0004 }
        deliver(network)
        val found = results.single() as MapLocationResult.Found
        assertEquals(network.latitude, found.fix.coordinate.latitudeDeg, 0.0)
        assertEquals(90f, found.fix.accuracyM)
        assertTrue(listeners().isEmpty())
    }

    @Test fun queuedGpsObservationFromBeforeReenableCannotSeedTheNewPair() {
        source.request(results::add)
        deliver(fix())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val queued = fix()
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(Looper.getMainLooper()).idle()
        listeners().single().onLocationChanged(queued)
        assertTrue(results.isEmpty())
        deliver(fix())
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        deliver(fix())
        assertTrue(results.single() is MapLocationResult.Found)
        assertTrue(listeners().isEmpty())
    }

    @Test fun disablingGpsCannotPromoteItsUnconfirmedCandidateAtTimeout() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(24))
        deliver(fix())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun disablingGpsKeepsTheFreshNetworkCandidateAtTimeout() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(24))
        val network = fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 90f; latitude = 30.0004 }
        deliver(network)
        deliver(fix())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        val found = results.single() as MapLocationResult.Found
        assertEquals(network.elapsedRealtimeNanos, found.observedAtElapsedRealtimeNanos)
        assertEquals(network.latitude, found.fix.coordinate.latitudeDeg, 0.0)
        assertEquals(90f, found.fix.accuracyM)
        assertTrue(listeners().isEmpty())
    }

    @Test fun networkProviderInterruptionDoesNotDiscardTheGpsCandidate() {
        source.request(results::add)
        deliver(fix())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        shadowOf(manager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        deliver(fix())
        assertTrue(results.single() is MapLocationResult.Found)
        assertTrue(listeners().isEmpty())
    }

    @Test fun gpsReenableDoesNotRestartTheOriginalThirtySecondDeadline() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(23))
        deliver(fix())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(Looper.getMainLooper()).idle()
        deliver(fix())
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun qualityBoundaryIncludesTwentyMetersButOneRecentFixCannotFallback() {
        source.request(results::add)
        deliver(fix().apply { accuracy = 20.01f })
        assertTrue(results.isEmpty())
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 20f })
        assertTrue(results.isEmpty())
        // This is a new GPS observation, rather than revised quality for the same timestamp.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        deliver(fix().apply { accuracy = 20f })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        deliver(fix().apply { accuracy = 20f })
        assertEquals(20f, (results.single() as MapLocationResult.Found).fix.accuracyM)
        results.clear()
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        deliver(fix().apply { accuracy = 35f })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun delayedAccurateCallbacksNeitherCompleteNorReplaceFreshCandidate() {
        source.request(results::add)
        val delayedGood = fix().apply { accuracy = 5f }
        val delayedBest = fix().apply { accuracy = 30f }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(24))
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 80f })
        deliver(delayedGood)
        deliver(delayedBest)
        assertTrue(results.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun enablingGpsDoesNotWaitForAProviderThisRequestDidNotSubscribeTo() {
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        source.request(results::add)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 100f })
        assertEquals(100f, (results.single() as MapLocationResult.Found).fix.accuracyM)
        assertTrue(listeners().isEmpty())
    }

    @Test fun expirationDoesNotPromoteAnUnconfirmedWorseFix() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(19))
        deliver(fix().apply { accuracy = 30f })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        deliver(fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 80f })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun unconfirmedEqualAccuracyObservationsCannotFallback() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        val old = fix().apply { accuracy = 35f; latitude = 30.01 }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        deliver(fix().apply { accuracy = 35f; latitude = 30.02 })
        deliver(old)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun coarseOnlyUsesNetworkAndReportsApproximatePosition() {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        source.request(results::add)
        deliver(fix(LocationManager.GPS_PROVIDER))
        assertTrue(results.isEmpty())
        deliver(fix(LocationManager.NETWORK_PROVIDER))
        assertTrue((results.single() as MapLocationResult.Found).fix.approximate)
        assertTrue(listeners().isEmpty())
    }

    @Test fun thirtySecondTimeoutIsRecoverableAndCleansListener() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(29))
        assertTrue(results.isEmpty())
        assertFalse(listeners().isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
        source.request(results::add)
        confirmGps()
        assertTrue(results.last() is MapLocationResult.Found)
    }

    @Test fun freshConfirmationAtDeadlineCannotBeatTheQueuedTimeout() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(28))
        deliver(fix())
        val active = listeners().single()
        // Advance observation time without dispatching the queued timeout/access check.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        active.onLocationChanged(fix())
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, results.size)
    }

    @Test fun freshNetworkCallbackAfterDeadlineCannotCompleteAnApproximateRequest() {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        source.request(results::add)
        val active = listeners().single()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(31))
        active.onLocationChanged(fix(LocationManager.NETWORK_PROVIDER))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, results.size)
    }

    @Test fun confirmationOneMillisecondBeforeDeadlineStillCompletes() {
        source.request(results::add)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(28))
        deliver(fix())
        val active = listeners().single()
        ShadowSystemClock.advanceBy(Duration.ofMillis(1999))
        val observed = fix()
        active.onLocationChanged(observed)
        assertEquals(observed.elapsedRealtimeNanos,
            (results.single() as MapLocationResult.Found).observedAtElapsedRealtimeNanos)
        assertTrue(listeners().isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(1, results.size)
    }

    @Test fun staleInvalidAndMockFixesRemainWaitingForUsablePosition() {
        source.request(results::add)
        deliver(fix().apply { elapsedRealtimeNanos = -1 })
        deliver(fix().apply { latitude = Double.NaN })
        deliver(fix().apply { accuracy = Float.POSITIVE_INFINITY })
        deliver(fix().apply {
            javaClass.getDeclaredMethod("setIsFromMockProvider", Boolean::class.javaPrimitiveType).invoke(this, true)
        })
        assertTrue(results.isEmpty())
        assertFalse(listeners().isEmpty())
        confirmGps()
        assertTrue(results.single() is MapLocationResult.Found)
    }

    @Test fun permissionRevocationCancelsWithoutAnyLocationAndNoLateResult() {
        source.request(results::add)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
        deliver(fix())
        assertEquals(1, results.size)
    }

    @Test fun cancelAndMissingPermissionsNeverLeaveAListenerOrTimeout() {
        source.request(results::add)
        source.cancel()
        deliver(fix())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertTrue(results.isEmpty())
        assertTrue(listeners().isEmpty())
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        source.request(results::add)
        assertTrue(results.single() is MapLocationResult.Failed)
        assertTrue(listeners().isEmpty())
    }

    @Test fun mapCancellationAndCompletionDoNotRemoveAnotherGpsConsumer() {
        var otherFixes = 0
        val other = object : LocationListener {
            override fun onLocationChanged(location: Location) { otherFixes++ }
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
            @Deprecated("Legacy callback")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, other, Looper.getMainLooper())
        try {
            source.request(results::add)
            source.cancel()
            assertEquals(listOf(other), listeners().toList())
            deliver(fix())
            assertEquals(1, otherFixes)
            assertTrue(results.isEmpty())
            source.request(results::add)
            deliver(fix())
            assertEquals(2, otherFixes)
            assertTrue(results.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            deliver(fix())
            assertEquals(3, otherFixes)
            assertTrue(results.single() is MapLocationResult.Found)
            assertEquals(listOf(other), listeners().toList())
        } finally { manager.removeUpdates(other) }
    }
}
