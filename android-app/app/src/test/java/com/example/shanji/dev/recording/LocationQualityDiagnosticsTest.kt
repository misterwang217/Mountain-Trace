package com.example.shanji.dev.recording

import android.location.GnssStatus
import android.location.Location
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LocationQualityDiagnosticsTest {
    @get:Rule val temp = TemporaryFolder()
    private val session = "00000000-0000-0000-0000-000000000083"
    private val token = "a".repeat(32)
    private fun status(): GnssStatus {
        val wrap = GnssStatus::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType,
            IntArray::class.java, FloatArray::class.java, FloatArray::class.java, FloatArray::class.java, FloatArray::class.java)
        wrap.isAccessible = true
        return wrap.newInstance(3, intArrayOf(4, 4, 0), floatArrayOf(30f, 40f, 10f),
            FloatArray(3), FloatArray(3), FloatArray(3)) as GnssStatus
    }
    @Test fun statusIsBoundedInAgeAndNeverSurvivesReplacementOrStop() {
        val callbacks = mutableListOf<GnssStatus.Callback>(); val removed = mutableListOf<GnssStatus.Callback>(); var now = 100L
        val monitor = RecordingGnssDiagnostics({ callbacks += it; true }, { removed += it }, { now })
        assertEquals("inactive", monitor.snapshot(now).state)
        monitor.start(); assertEquals("waiting", monitor.snapshot(now).state)
        callbacks[0].onSatelliteStatusChanged(status())
        val fresh = monitor.snapshot(now)
        assertEquals(3, fresh.entries); assertEquals(2, fresh.usedEntries); assertEquals(35.0, fresh.usedCn0MeanDbHz!!, 0.0)
        assertEquals("available", monitor.snapshot(now + 10_000_000_000L).state)
        assertEquals("stale", monitor.snapshot(now + 10_000_000_001L).state)
        assertEquals("stale", monitor.snapshot(now - 1).state)
        monitor.start(); assertEquals(listOf(callbacks[0]), removed)
        callbacks[0].onSatelliteStatusChanged(status()); assertEquals("waiting", monitor.snapshot(now).state)
        now++; callbacks[1].onSatelliteStatusChanged(status()); assertEquals("available", monitor.snapshot(now).state)
        callbacks[1].onStopped(); assertEquals("waiting", monitor.snapshot(now).state)
        monitor.stop(); callbacks[1].onSatelliteStatusChanged(status()); assertEquals("inactive", monitor.snapshot(now).state)
    }
    @Test fun registrationAndRemovalFailuresRemainDiagnosticOnly() {
        var cb: GnssStatus.Callback? = null
        val monitor = RecordingGnssDiagnostics({ cb = it; throw SecurityException() }, { throw IllegalStateException() }, { 0 })
        monitor.start(); assertEquals("registration_failed", monitor.snapshot(0).state)
        cb!!.onSatelliteStatusChanged(status()); assertEquals("registration_failed", monitor.snapshot(0).state)
        monitor.stop(); assertEquals("inactive", monitor.snapshot(0).state)
        val rejected = RecordingGnssDiagnostics({ false }, {}, { 0 }); rejected.start()
        assertEquals("registration_failed", rejected.snapshot(0).state)
    }
    @Test fun missingQualityIsUnknownRatherThanZeroAndFutureAgeIsUnknown() {
        val location = Location("gps").apply { elapsedRealtimeNanos = 500 }
        val snapshot = LocationQualitySnapshot.capture(location, 400, GnssQualitySnapshot("waiting"))
        assertNull(snapshot.observationAgeMs); assertTrue(snapshot.metrics.values.all { it == null })
        location.speed = Float.NaN; location.accuracy = -2f
        assertTrue(LocationQualitySnapshot.capture(location, 500, snapshot.gnss).metrics.values.all { it == null })
    }
    @Test fun observedQualityIsCopiedWithoutLocationCoordinatesOrIdentity() {
        val location = Location("private-provider").apply {
            latitude = 30.123456789; longitude = 120.123456789; time = 1790000000000
            elapsedRealtimeNanos = 1_000_000_000; accuracy = 7f; speed = 1.5f
            speedAccuracyMetersPerSecond = .4f; bearing = 90f; bearingAccuracyDegrees = 10f
        }
        val snapshot = LocationQualitySnapshot.capture(location, 1_050_000_000, GnssQualitySnapshot("waiting"))
        location.speed = 100f
        val file = temp.newFile(); val log = LocationQualityDiagnosticLog(file, 1_000_000_000, token)
        assertTrue(log.append(session, 3, 1_050_000_000, snapshot)); val text = file.readText(); val json = JSONObject(text)
        assertEquals(50, json.getLong("callbackRelativeMs")); assertEquals(50, json.getLong("observationAgeMs"))
        assertEquals(2, json.getInt("version")); assertEquals(1_000_000_000L, json.getLong("observationElapsedNanos"))
        assertEquals(1.5, json.getDouble("speedMps"), 0.0)
        assertEquals("52ac9a1eb97945a6fa2eda60c4c78e52b1a441e02b760b904182121606471a87", json.getString("sessionToken"))
        for (secret in listOf(session, "30.123456789", "120.123456789", "1790000000000", "private-provider")) assertFalse(text.contains(secret))
    }
    @Test fun logIsStrictAboutPrivateStringsAndFiniteNumbersAndBoundsBothFiles() {
        val file = temp.newFile(); val log = LocationQualityDiagnosticLog(file, 0, token, 1024)
        val value = LocationQualitySnapshot(null, mapOf("speedMps" to Double.NaN, "private-key" to 4.0), GnssQualitySnapshot("secret\n"))
        assertFalse(log.append("secret-id", 1, 0, value))
        repeat(10) { assertTrue(log.append(session, 1, it.toLong(), value)) }
        for (part in listOf(file, File(file.parentFile, "${file.name}.previous"))) {
            assertTrue(part.length() <= 1024)
            for (line in part.readLines()) { val j = JSONObject(line); assertTrue(j.isNull("speedMps")); assertEquals("read_failed", j.getString("gnssState")) }
            assertFalse(part.readText().contains("private-key")); assertFalse(part.readText().contains("secret"))
        }
    }
    @Test fun failedStorageReturnsFalseWithoutThrowing() {
        val blocked = temp.newFile()
        val log = LocationQualityDiagnosticLog(File(blocked, "log"), 0, token)
        assertFalse(log.append(session, 1, 0, LocationQualitySnapshot(null, emptyMap(), GnssQualitySnapshot("inactive"))))
    }
}
