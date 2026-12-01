package com.example.shanji.dev.ui.map

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import com.example.shanji.dev.domain.track.Wgs84Coordinate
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

/** Callback source/time facts only, not a physical accuracy or recording test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MapNavigationObservationTest {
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
    private fun advance(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
    private fun listener(): LocationListener = shadowOf(manager).getRequestLocationUpdateListeners().single()
    private fun fix(provider: String = LocationManager.GPS_PROVIDER): Location = Location(provider).apply {
        latitude = 30.0; longitude = 120.0; accuracy = 8f
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }
    private fun found() = results.single() as MapLocationResult.Found
    private fun networkOnly() {
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun legacyFoundDoesNotInventGpsMetadata() {
        val legacy = MapLocationResult.Found(MapLocationFix(Wgs84Coordinate(30.0, 120.0), 8f, false), 123L)
        assertNull(legacy.observation)
        assertEquals(123L, legacy.observedAtElapsedRealtimeNanos)
    }

    @Test fun gpsMetadataKeepsSensorTimeSeparateFromCallbackReceipt() {
        source.request(results::add)
        listener().onLocationChanged(fix())
        advance(1000)
        val second = fix().apply { speed = 2.5f; bearing = 135.5f }
        advance(200)
        val receivedAt = SystemClock.elapsedRealtimeNanos()
        listener().onLocationChanged(second)
        val result = found()
        val metadata = requireNotNull(result.observation)
        assertEquals(LocationManager.GPS_PROVIDER, metadata.provider)
        assertEquals(second.elapsedRealtimeNanos, result.observedAtElapsedRealtimeNanos)
        assertEquals(receivedAt, metadata.receivedAtElapsedRealtimeNanos)
        assertTrue(metadata.receivedAtElapsedRealtimeNanos > result.observedAtElapsedRealtimeNanos)
        assertTrue(metadata.requestGeneration > 0L)
        assertEquals(2.5, requireNotNull(metadata.speedMetersPerSecond), 0.0)
        assertEquals(135.5, requireNotNull(metadata.bearingDegrees), 0.0)
    }

    @Test fun networkSourceAndMissingOptionalFieldsRemainExplicit() {
        networkOnly()
        source.request(results::add)
        val location = fix(LocationManager.NETWORK_PROVIDER)
        listener().onLocationChanged(location)
        val metadata = requireNotNull(found().observation)
        assertEquals(LocationManager.NETWORK_PROVIDER, metadata.provider)
        assertNull(metadata.speedMetersPerSecond)
        assertNull(metadata.bearingDegrees)
    }

    @Test fun timeoutFallbackPreservesOriginalCandidateReceiptAndSource() {
        source.request(results::add)
        advance(25000)
        val network = fix(LocationManager.NETWORK_PROVIDER).apply { accuracy = 90f; speed = 1.25f; bearing = 45f }
        val receivedAt = SystemClock.elapsedRealtimeNanos()
        listener().onLocationChanged(network)
        assertTrue(results.isEmpty())
        advance(2000)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowOf(Looper.getMainLooper()).idle()
        advance(3000)
        val result = found()
        val metadata = requireNotNull(result.observation)
        assertEquals(network.elapsedRealtimeNanos, result.observedAtElapsedRealtimeNanos)
        assertEquals(receivedAt, metadata.receivedAtElapsedRealtimeNanos)
        assertTrue(SystemClock.elapsedRealtimeNanos() > metadata.receivedAtElapsedRealtimeNanos)
        assertEquals(LocationManager.NETWORK_PROVIDER, metadata.provider)
        assertEquals(1.25, requireNotNull(metadata.speedMetersPerSecond), 0.0)
    }

    @Test fun unknownOrMissingProviderCannotBecomeAGpsOrNetworkObservation() {
        networkOnly()
        source.request(results::add)
        val active = listener()
        active.onLocationChanged(fix("fused"))
        active.onLocationChanged(fix().apply { provider = null })
        assertTrue(results.isEmpty())
        active.onLocationChanged(fix(LocationManager.NETWORK_PROVIDER))
        assertEquals(LocationManager.NETWORK_PROVIDER, requireNotNull(found().observation).provider)
    }

    @Test fun invalidOptionalSpeedAndBearingDoNotRejectOtherwiseValidNetworkFix() {
        networkOnly()
        for ((speedValue, bearingValue) in listOf(-1f to 360f, Float.NaN to Float.NaN,
            Float.POSITIVE_INFINITY to Float.NEGATIVE_INFINITY)) {
            results.clear()
            source.request(results::add)
            // Platform normally normalizes bearings; malformed provider values must still be safe.
            val invalid = object : Location(LocationManager.NETWORK_PROVIDER) {
                override fun hasSpeed() = true
                override fun getSpeed() = speedValue
                override fun hasBearing() = true
                override fun getBearing() = bearingValue
            }.apply {
                latitude = 30.0; longitude = 120.0; accuracy = 8f
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            }
            listener().onLocationChanged(invalid)
            val metadata = requireNotNull(found().observation)
            assertNull(metadata.speedMetersPerSecond)
            assertNull(metadata.bearingDegrees)
        }
    }

    @Test fun completedAndCanceledRequestsHaveDistinctSourceGeneration() {
        networkOnly()
        source.request(results::add)
        val oldListener = listener()
        oldListener.onLocationChanged(fix(LocationManager.NETWORK_PROVIDER))
        val firstGeneration = requireNotNull(found().observation).requestGeneration
        results.clear()
        source.request(results::add)
        oldListener.onLocationChanged(fix(LocationManager.NETWORK_PROVIDER))
        assertTrue(results.isEmpty())
        listener().onLocationChanged(fix(LocationManager.NETWORK_PROVIDER))
        assertTrue(requireNotNull(found().observation).requestGeneration > firstGeneration)
    }
}
