package com.example.shanji.dev.recording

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
class RawGnssObservationLogTest {
    @get:Rule val temp = TemporaryFolder()
    private val session = "00000000-0000-0000-0000-000000000206"
    private fun measurement() = RawGnssObservationMeasurement(1, 7, 9, 9_007_199_254_740_993L, 100, 1, 0,
        timeOffsetNanos = -0.25, cn0DbHz = 35.5, pseudorangeRateMetersPerSecond = -3.5,
        pseudorangeRateUncertaintyMetersPerSecond = 0.2, adrMeters = -12.5, adrUncertaintyMeters = 0.1,
        carrierFrequencyHz = 1_575_420_000.0, automaticGainControlDb = -10.0)
    private fun epoch() = RawGnssObservationEpoch(2_000_000_000L, 3,
        RawGnssObservationClock(9_007_199_254_740_993L, 1, fullBiasNanos = -9_007_199_254_740_993L,
            biasNanos = -0.25, biasUncertaintyNanos = 1.0, driftNanosPerSecond = -0.1,
            driftUncertaintyNanosPerSecond = 0.2, timeUncertaintyNanos = 0.3,
            elapsedRealtimeNanos = 1_900_000_000L, elapsedRealtimeUncertaintyNanos = 5.0), listOf(measurement()))
    private fun write(log: RawGnssObservationLog, value: RawGnssObservationEpoch = epoch(), ordinal: Long = 0) =
        log.append(session, 3, ordinal, 2_000_000_000L, value, RawGnssObservation.timeQuality(value, 2_000_000_000L))

    @Test fun coreFieldsRoundTripWithoutLongPrecisionLossOrPositionClaims() {
        val file = temp.newFile()
        assertTrue(write(RawGnssObservationLog(file, "a".repeat(32))))
        val text = file.readText()
        val frame = JSONObject(text)
        assertEquals(2, frame.getInt("version"))
        assertEquals("shanji-raw-gnss-core/v2", frame.getString("schema"))
        assertFalse(text.contains(session))
        assertFalse(text.contains("latitude")); assertFalse(text.contains("longitude"))
        assertFalse(frame.getBoolean("completeRecording")); assertFalse(frame.getBoolean("ephemerisIncluded"))
        assertFalse(frame.getBoolean("positionAccuracyVerified")); assertFalse(frame.getBoolean("positionModified"))
        assertEquals(9_007_199_254_740_993L, frame.getJSONObject("clock").getLong("timeNanos"))
        assertEquals(-9_007_199_254_740_993L, frame.getJSONObject("clock").getLong("fullBiasNanos"))
        val m = frame.getJSONArray("measurements").getJSONObject(0)
        assertEquals(9_007_199_254_740_993L, m.getLong("receivedSvTimeNanos"))
        assertEquals(-0.25, m.getDouble("timeOffsetNanos"), 0.0)
        assertEquals(-3.5, m.getDouble("pseudorangeRateMetersPerSecond"), 0.0)
        assertEquals(-12.5, m.getDouble("adrMeters"), 0.0)
        assertEquals(16, m.length()); assertEquals(10, frame.getJSONObject("clock").length())
        assertEquals(100_000_000L, frame.getJSONObject("timeQuality").getLong("measurementAgeNanos"))
    }
    @Test fun optionalFieldsStayNullAndNoReceiptSubstitutesMeasurementTime() {
        val file = temp.newFile()
        val value = epoch().copy(clock = RawGnssObservationClock(100, 0),
            measurements = listOf(RawGnssObservationMeasurement(1, 7, 0, 100, 1, 0, 0)))
        assertTrue(write(RawGnssObservationLog(file, "a".repeat(32)), value))
        val frame = JSONObject(file.readText())
        assertTrue(frame.getJSONObject("clock").isNull("elapsedRealtimeNanos"))
        assertTrue(frame.getJSONObject("timeQuality").isNull("measurementAgeNanos"))
        assertTrue(frame.getJSONArray("measurements").getJSONObject(0).isNull("carrierFrequencyHz"))
        assertTrue(frame.getJSONArray("measurements").getJSONObject(0).isNull("codeType"))
    }
    @Test fun codeTypeRoundTripsRawTextAndChangesByteFingerprintOnlyWithItsField() {
        val frames = listOf<String?>(null, "C", "Unknown", "future\"code\\value").map { code ->
            val file = temp.newFile()
            assertTrue(write(RawGnssObservationLog(file, "a".repeat(32)),
                epoch().copy(measurements = listOf(measurement().copy(codeType = code)))))
            val frame = JSONObject(file.readText())
            val item = frame.getJSONArray("measurements").getJSONObject(0)
            if (code == null) assertTrue(item.isNull("codeType")) else assertEquals(code, item.getString("codeType"))
            file.readBytes() to frame
        }
        val digests = frames.map { (bytes, _) -> java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toList() }
        assertEquals(frames.size, digests.toSet().size)
        val base = frames.first().second
        for ((_, frame) in frames.drop(1)) {
            frame.getJSONArray("measurements").getJSONObject(0).put("codeType", JSONObject.NULL)
            assertEquals(base.toString(), frame.toString())
        }
    }
    @Test fun productionCodecInteropFixturesExportOnlyWhenExplicitlyRequested() {
        val destination = System.getenv("SHANJI_239_INTEROP_OUT") ?: return
        val directory = File(destination)
        require(directory.isAbsolute && directory.isDirectory)
        val cases = listOf("c" to "C", "unknown" to "UNKNOWN", "missing" to null,
            "escaped" to "future\"code\\value")
        for ((name, code) in cases) {
            val fixture = File(directory, "android-raw-gnss-v2-$name.jsonl")
            check(fixture.createNewFile()) { "Refuse to overwrite interop evidence: $name" }
            assertTrue(write(RawGnssObservationLog(fixture, "a".repeat(32)),
                epoch().copy(measurements = listOf(measurement().copy(codeType = code)))))
            assertEquals(1, fixture.readLines().size)
            val frame = JSONObject(fixture.readText())
            assertEquals(2, frame.getInt("version"))
            val item = frame.getJSONArray("measurements").getJSONObject(0)
            if (code == null) assertTrue(item.isNull("codeType")) else assertEquals(code, item.getString("codeType"))
        }
    }
    @Test fun unsafeExternallyInjectedCodeTypeRejectsWholeDiagnosticWithoutTouchingPriorBytes() {
        val file = temp.newFile(); val log = RawGnssObservationLog(file, "a".repeat(32))
        assertTrue(write(log))
        val before = file.readBytes()
        for (code in listOf("", "C".repeat(65), "C\n", "é")) {
            assertFalse(write(log, epoch().copy(measurements = listOf(measurement().copy(codeType = code)))))
            assertArrayEquals(before, file.readBytes())
        }
    }
    @Test fun nonfiniteInjectionWrongGenerationAndInvalidIdentityCannotWrite() {
        val file = temp.newFile(); val log = RawGnssObservationLog(file, "a".repeat(32))
        assertFalse(write(log, epoch().copy(measurements = listOf(measurement().copy(cn0DbHz = Double.NaN)))))
        assertFalse(write(log, epoch().copy(registration = 4)))
        assertFalse(log.append("invalid", 3, 0, 2_000_000_000L, epoch(), RawGnssObservation.timeQuality(epoch(), 2_000_000_000L)))
        assertEquals(0L, file.length())
    }
    @Test fun resourceLimitsRejectWholeEpochWithoutSilentTruncation() {
        val file = temp.newFile(); val log = RawGnssObservationLog(file, "a".repeat(32), 4096)
        assertFalse(write(log, epoch().copy(measurements = List(257) { measurement() })))
        assertFalse(write(log, epoch().copy(measurements = List(20) { measurement() })))
        assertEquals(0L, file.length())
    }
    @Test fun rotationKeepsWellFormedFramesAndBoundedExplicitlyIncompleteRetention() {
        val file = temp.newFile(); val log = RawGnssObservationLog(file, "a".repeat(32), 4096)
        repeat(20) { assertTrue(write(log, ordinal = it.toLong())) }
        val previous = File(file.parentFile, file.name + ".previous")
        assertTrue(previous.exists())
        for (part in listOf(file, previous)) {
            assertTrue(part.length() <= 4096)
            part.readLines().forEach { line ->
                val frame = JSONObject(line)
                assertTrue(frame.getBoolean("retentionBounded"))
                assertFalse(frame.getBoolean("completeRecording"))
            }
        }
        assertEquals(19L, JSONObject(file.readLines().last()).getLong("ordinal"))
    }
    @Test fun oversizedExistingFileAndStorageFailureCannotDeleteEvidenceOrThrow() {
        val file = temp.newFile(); file.writeBytes(ByteArray(4097) { 1 })
        val before = file.readBytes()
        assertFalse(write(RawGnssObservationLog(file, "a".repeat(32), 4096)))
        assertArrayEquals(before, file.readBytes())
        assertFalse(write(RawGnssObservationLog(temp.newFolder(), "a".repeat(32))))
    }
}
