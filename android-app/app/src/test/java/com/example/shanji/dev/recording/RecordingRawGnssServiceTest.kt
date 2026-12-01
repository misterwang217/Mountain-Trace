package com.example.shanji.dev.recording

import android.Manifest
import android.location.LocationManager
import com.example.shanji.dev.recording.RecordingStatus.WAITING_FOR_FIRST_FIX
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RecordingRawGnssServiceTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var service: RecordingLocationService
    private lateinit var dispatcher: SamplingDiagnosticDispatcher
    private val session = "00000000-0000-0000-0000-000000000205"
    private fun field(name: String) = RecordingLocationService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun invoke(name: String, parameter: Class<*>? = null, value: Any? = null) {
        val method = if (parameter == null) RecordingLocationService::class.java.getDeclaredMethod(name)
            else RecordingLocationService::class.java.getDeclaredMethod(name, parameter)
        method.isAccessible = true
        if (parameter == null) method.invoke(service) else method.invoke(service, value)
    }
    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(LocationManager::class.java)
        shadowOf(manager).setLocationEnabled(true)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        service = Robolectric.buildService(RecordingLocationService::class.java).create().get()
        // Isolate existing lifecycle/quality behavior; production warm-up is tested separately.
        service.startFixGateFactory = { com.example.shanji.dev.recording.RecordingStartFixGate(0L, 1, 20.0) }
        field("currentSessionId").set(service, session)
        dispatcher = SamplingDiagnosticDispatcher()
        field("samplingDiagnosticDispatcher").set(service, dispatcher)
    }
    @After fun close() {
        service.onDestroy()
        (field("writer").get(service) as ExecutorService).awaitTermination(10, TimeUnit.SECONDS)
        dispatcher.close()
        dispatcher.executor.awaitTermination(10, TimeUnit.SECONDS)
    }
    @Test fun revokedFinePermissionRejectsBothDiagnosticRegistrationsWithoutCreatingSession() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val gnss = field("gnssDiagnostics").get(service) as RecordingGnssDiagnostics
        val raw = field("rawGnssDiagnostics").get(service) as RecordingRawGnssDiagnostics
        gnss.start()
        raw.start(7L)
        assertEquals("registration_failed", gnss.snapshot(100L).state)
        assertEquals("registration_failed", raw.snapshot(100L).state)
        assertNull(field("locationListener").get(service))
        assertNull(field("activeRow").get(service))
    }
    @Test fun rawRegistrationFailureCannotStopGpsRecording() {
        val raw = RecordingRawGnssDiagnostics(register = { throw SecurityException() }, unregister = {}, now = { 100L })
        field("rawGnssDiagnostics").set(service, raw)
        invoke("requestLocationUpdates", String::class.java, session)
        assertNotNull(field("locationListener").get(service))
        assertTrue(field("acceptingLocations").getBoolean(service))
        assertEquals(WAITING_FOR_FIRST_FIX, (field("currentState").get(service) as RecordingServiceState).status)
        assertEquals("registration_failed", raw.snapshot(100L).state)
    }
    @Test fun restartingGpsBindsFreshGenerationAndRemovalUnregistersRaw() {
        var registers = 0
        var removals = 0
        val raw = RecordingRawGnssDiagnostics(register = { registers++; true }, unregister = { removals++ }, now = { 100L })
        field("rawGnssDiagnostics").set(service, raw)
        invoke("requestLocationUpdates", String::class.java, session)
        val first = field("locationRegistrationEpoch").getLong(service)
        assertEquals(first, raw.snapshot(100L).generation)
        invoke("requestLocationUpdates", String::class.java, session)
        assertEquals(first + 1, raw.snapshot(100L).generation)
        assertEquals(2, registers)
        assertEquals(1, removals)
        invoke("removeLocationUpdates")
        assertEquals(2, removals)
        assertEquals("inactive", raw.snapshot(100L).state)
    }
    @Test fun repeatedRequestWithDisabledGpsRemovesExistingRawAndGpsSubscriptions() {
        var removals = 0
        val raw = RecordingRawGnssDiagnostics(register = { true }, unregister = { removals++ }, now = { 100L })
        field("rawGnssDiagnostics").set(service, raw)
        invoke("requestLocationUpdates", String::class.java, session)
        assertEquals("waiting", raw.snapshot(100L).state)
        val manager = RuntimeEnvironment.getApplication().getSystemService(LocationManager::class.java)
        shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        invoke("requestLocationUpdates", String::class.java, session)
        assertFalse(field("acceptingLocations").getBoolean(service))
        assertNull(field("locationListener").get(service))
        assertEquals(1, removals)
        assertEquals("inactive", raw.snapshot(100L).state)
        assertEquals(RecordingStatus.GPS_PROVIDER_UNAVAILABLE,
            (field("currentState").get(service) as RecordingServiceState).status)
    }
    @Test fun rawSummaryCanLogWithoutGpsFixButCannotRetagOldGeneration() {
        val file = File(temp.root, "raw.jsonl")
        field("rawGnssLog").set(service, RawGnssDiagnosticLog(file, "a".repeat(32)))
        field("acceptingLocations").setBoolean(service, true)
        field("locationRegistrationEpoch").setLong(service, 3L)
        fun summary(generation: Long) = invoke("traceRawGnssSnapshot", RawGnssDiagnosticSnapshot::class.java,
            RawGnssDiagnosticSnapshot("waiting", generation = generation))
        summary(1L)
        dispatcher.executor.submit {}.get(10, TimeUnit.SECONDS)
        assertFalse(file.exists())
        summary(3L)
        dispatcher.executor.submit {}.get(10, TimeUnit.SECONDS)
        assertTrue(file.readText().contains("\"registration\":3"))
        assertNull(field("lastAcceptedFix").get(service))
        assertNull(field("activeRow").get(service))
        val before = file.readBytes()
        field("acceptingLocations").setBoolean(service, false)
        summary(3L)
        dispatcher.executor.submit {}.get(10, TimeUnit.SECONDS)
        assertArrayEquals(before, file.readBytes())
    }
}
