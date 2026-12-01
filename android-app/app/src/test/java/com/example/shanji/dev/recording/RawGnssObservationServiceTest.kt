package com.example.shanji.dev.recording

import android.location.GnssClock
import android.location.GnssMeasurement
import android.location.GnssMeasurementsEvent
import android.os.SystemClock
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RawGnssObservationServiceTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var service: RecordingLocationService
    private lateinit var dispatcher: SamplingDiagnosticDispatcher
    private lateinit var file: File
    private val session = "00000000-0000-0000-0000-000000000206"
    private fun field(name: String) = RecordingLocationService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun event(): GnssMeasurementsEvent {
        val clock = GnssClock::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        GnssClock::class.java.getDeclaredMethod("setTimeNanos", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(clock, 100L)
        val constructor = GnssMeasurementsEvent::class.java.declaredConstructors.first {
            it.parameterTypes.size == 2 && it.parameterTypes[0] == GnssClock::class.java
        }.apply { isAccessible = true }
        val values: Any = if (constructor.parameterTypes[1].isArray) emptyArray<GnssMeasurement>() else emptyList<GnssMeasurement>()
        return constructor.newInstance(clock, values) as GnssMeasurementsEvent
    }
    private fun trace(generation: Long, raw: GnssMeasurementsEvent = event()) {
        RecordingLocationService::class.java.getDeclaredMethod("traceRawGnssEvent", GnssMeasurementsEvent::class.java,
            Long::class.javaPrimitiveType, Long::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(service, raw, generation, SystemClock.elapsedRealtimeNanos())
        dispatcher.executor.submit {}.get(10, TimeUnit.SECONDS)
    }
    @Before fun setup() {
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        dispatcher = SamplingDiagnosticDispatcher()
        file = File(temp.root, "raw.jsonl")
        field("samplingDiagnosticDispatcher").set(service, dispatcher)
        field("rawObservationLog").set(service, RawGnssObservationLog(file, "a".repeat(32)))
        field("currentSessionId").set(service, session)
        field("locationRegistrationEpoch").setLong(service, 3)
        field("acceptingLocations").setBoolean(service, true)
    }
    @After fun close() {
        service.onDestroy()
        (field("writer").get(service) as ExecutorService).awaitTermination(10, TimeUnit.SECONDS)
        dispatcher.close(); dispatcher.executor.awaitTermination(10, TimeUnit.SECONDS)
    }
    @Test fun rawEpochArchivesWithoutGpsFixAndCannotRetagOldRegistration() {
        trace(1)
        assertFalse(file.exists())
        trace(3)
        val frame = JSONObject(file.readText())
        assertEquals(3L, frame.getLong("registration"))
        assertEquals(100L, frame.getJSONObject("clock").getLong("timeNanos"))
        assertTrue(frame.getJSONObject("clock").isNull("elapsedRealtimeNanos"))
        assertEquals(0, frame.getJSONArray("measurements").length())
        assertNull(field("activeRow").get(service)); assertNull(field("lastAcceptedFix").get(service))
        val before = file.readBytes()
        field("acceptingLocations").setBoolean(service, false)
        trace(3)
        assertArrayEquals(before, file.readBytes())
    }
    @Test fun removingSubscriptionsClearsPriorEpochAndResumeBeginsNewClockChain() {
        trace(3)
        assertNotNull(field("previousRawEpoch").get(service))
        RecordingLocationService::class.java.getDeclaredMethod("removeLocationUpdates").apply { isAccessible = true }.invoke(service)
        assertNull(field("previousRawEpoch").get(service))
        val generation = field("locationRegistrationEpoch").getLong(service)
        assertEquals(4L, generation)
        trace(generation)
        val frame = JSONObject(file.readLines().last())
        assertFalse(frame.getJSONObject("timeQuality").getBoolean("previousEpochComparable"))
        assertEquals(1L, frame.getLong("ordinal"))
    }
    @Test fun storageFailureOnlyLosesDiagnosticEvidence() {
        field("rawObservationLog").set(service, RawGnssObservationLog(temp.newFolder(), "a".repeat(32)))
        trace(3)
        assertEquals(1L, dispatcher.stats().writeFailures)
        assertTrue(field("acceptingLocations").getBoolean(service))
        assertNull(field("activeRow").get(service)); assertNull(field("lastAcceptedFix").get(service))
    }
}
