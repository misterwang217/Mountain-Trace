package com.example.shanji.dev.recording

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Local debug core observations. Bounded retention is never a complete-recording claim. */
internal class RawGnssObservationLog(
    private val file: File,
    private val instanceToken: String,
    private val maxBytes: Int = 2 * 1024 * 1024,
) {
    init { require(maxBytes >= 4096); require(instanceToken.matches(Regex("[0-9a-f]{32}"))) }

    fun append(sessionId: String, registration: Long, ordinal: Long, qualityCheckedAtElapsedNanos: Long,
               epoch: RawGnssObservationEpoch, quality: RawGnssObservationTimeQuality): Boolean = runCatching {
        require(sessionId.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
        require(registration >= 0 && epoch.registration == registration && ordinal >= 0)
        require(epoch.receivedAtElapsedNanos >= 0 && qualityCheckedAtElapsedNanos >= epoch.receivedAtElapsedNanos)
        require(epoch.measurements.size <= RawGnssFacts.MAX_MEASUREMENTS)
        fun number(value: Double?): String {
            if (value == null) return "null"
            require(value.isFinite())
            return value.toString()
        }
        fun codeType(value: String?): String {
            if (value == null) return "null"
            require(RawGnssObservation.boundedCodeType(value) == value)
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }
        fun fields(values: List<Pair<String, String>>) = values.joinToString(",", "{", "}") { (key, value) -> "\"$key\":$value" }
        val c = epoch.clock
        val clock = fields(listOf(
            "timeNanos" to c.timeNanos.toString(),
            "hardwareClockDiscontinuityCount" to c.hardwareClockDiscontinuityCount.toString(),
            "fullBiasNanos" to (c.fullBiasNanos?.toString() ?: "null"),
            "biasNanos" to number(c.biasNanos),
            "biasUncertaintyNanos" to number(c.biasUncertaintyNanos),
            "driftNanosPerSecond" to number(c.driftNanosPerSecond),
            "driftUncertaintyNanosPerSecond" to number(c.driftUncertaintyNanosPerSecond),
            "timeUncertaintyNanos" to number(c.timeUncertaintyNanos),
            "elapsedRealtimeNanos" to (c.elapsedRealtimeNanos?.toString() ?: "null"),
            "elapsedRealtimeUncertaintyNanos" to number(c.elapsedRealtimeUncertaintyNanos)))
        val measurements = epoch.measurements.joinToString(",", "[", "]") { m -> fields(listOf(
            "constellation" to m.constellation.toString(), "svid" to m.svid.toString(),
            "state" to m.state.toString(), "timeOffsetNanos" to number(m.timeOffsetNanos),
            "receivedSvTimeNanos" to m.receivedSvTimeNanos.toString(),
            "receivedSvTimeUncertaintyNanos" to m.receivedSvTimeUncertaintyNanos.toString(),
            "cn0DbHz" to number(m.cn0DbHz),
            "pseudorangeRateMetersPerSecond" to number(m.pseudorangeRateMetersPerSecond),
            "pseudorangeRateUncertaintyMetersPerSecond" to number(m.pseudorangeRateUncertaintyMetersPerSecond),
            "adrState" to m.adrState.toString(), "adrMeters" to number(m.adrMeters),
            "adrUncertaintyMeters" to number(m.adrUncertaintyMeters),
            "carrierFrequencyHz" to number(m.carrierFrequencyHz),
            "multipathIndicator" to m.multipathIndicator.toString(),
            "automaticGainControlDb" to number(m.automaticGainControlDb),
            "codeType" to codeType(m.codeType))) }
        val sessionToken = MessageDigest.getInstance("SHA-256")
            .digest(("shanji-diagnostic-session/v2:" + sessionId).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val flags = quality.flags.map { it.name }.sorted().joinToString(",", "[", "]") { "\"$it\"" }
        val time = fields(listOf("flags" to flags,
            "callbackAgeNanos" to (quality.callbackAgeNanos?.toString() ?: "null"),
            "measurementAgeNanos" to (quality.measurementAgeNanos?.toString() ?: "null"),
            "clockDiscontinuityChanged" to (quality.clockDiscontinuityChanged?.toString() ?: "null"),
            "previousEpochComparable" to quality.previousEpochComparable.toString()))
        val frame = "{\"version\":2,\"schema\":\"shanji-raw-gnss-core/v2\",\"instanceToken\":\"$instanceToken\"," +
            "\"sessionToken\":\"$sessionToken\",\"registration\":$registration,\"ordinal\":$ordinal," +
            "\"receivedAtElapsedNanos\":${epoch.receivedAtElapsedNanos},\"qualityCheckedAtElapsedNanos\":$qualityCheckedAtElapsedNanos," +
            "\"clock\":$clock,\"measurements\":$measurements,\"timeQuality\":$time," +
            "\"coreObservationFieldsPreserved\":true,\"allPlatformFieldsPreserved\":false," +
            "\"retentionBounded\":true,\"completeRecording\":false,\"ephemerisIncluded\":false," +
            "\"positionAccuracyVerified\":false,\"positionModified\":false}\n"
        val bytes = frame.toByteArray(Charsets.UTF_8)
        require(bytes.size <= maxBytes)
        val parent = checkNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val previous = File(parent, "${file.name}.previous")
        // Existing oversized files are not silently deleted. Failure affects diagnostics only.
        check(file.length() <= maxBytes && previous.length() <= maxBytes)
        if (file.length() > maxBytes - bytes.size) {
            check(!previous.exists() || previous.delete())
            check(file.renameTo(previous))
        }
        RandomAccessFile(file, "rw").use { output ->
            val originalLength = output.length()
            try {
                output.seek(originalLength)
                output.write(bytes)
            } catch (failure: Exception) {
                runCatching { output.setLength(originalLength) }
                throw failure
            }
        }
        true
    }.getOrDefault(false)
}
