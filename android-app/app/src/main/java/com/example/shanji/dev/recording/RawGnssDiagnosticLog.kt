package com.example.shanji.dev.recording

import java.io.File
import java.security.MessageDigest

/** Bounded capability summaries only, never coordinates, pseudoranges or a solver input. */
internal class RawGnssDiagnosticLog(
    private val file: File, private val instanceToken: String, private val maxBytes: Int = 64 * 1024,
) {
    init { require(maxBytes >= 2048); require(instanceToken.matches(Regex("[0-9a-f]{32}"))) }

    fun append(sessionId: String, registration: Long, loggedAtElapsedNanos: Long,
               value: RawGnssDiagnosticSnapshot): Boolean = runCatching {
        require(sessionId.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
        require(registration >= 0 && value.generation == registration && loggedAtElapsedNanos >= 0)
        require(value.state in setOf("inactive","waiting","available","stale","registration_failed",
            "read_failed","invalid_event","measurement_limit"))
        val token=MessageDigest.getInstance("SHA-256").digest(("shanji-diagnostic-session/v2:"+sessionId).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        fun count(v: Int?) = v?.takeIf { it in 0..256 }?.toString() ?: "null"
        fun time(v: Long?) = v?.takeIf { it >= 0 }?.toString() ?: "null"
        fun number(v: Double?, ratio: Boolean = false) = v?.takeIf {
            it.isFinite() && it >= 0 && (!ratio || it <= 1) }?.toString() ?: "null"
        val fields=linkedMapOf(
            "measurementCount" to count(value.measurementCount),
            "clockFieldAvailableCount" to count(value.clockFieldAvailableCount),
            "carrierFrequencyAvailableCount" to count(value.carrierFrequencyAvailableCount),
            "sameSatelliteMultiFrequencyCount" to count(value.sameSatelliteMultiFrequencyCount),
            "adrStateAvailableCount" to count(value.adrStateAvailableCount),
            "pseudorangeRateAvailableCount" to count(value.pseudorangeRateAvailableCount),
            "receivedSatelliteTimeAvailableCount" to count(value.receivedSatelliteTimeAvailableCount),
            "receivedAtElapsedNanos" to time(value.receivedAtElapsedNanos),
            "deliveryAgeMs" to time(value.deliveryAgeMs),
            "clockElapsedRealtimeNanos" to time(value.clockElapsedRealtimeNanos),
            "clockElapsedRealtimeUncertaintyNanos" to number(value.clockElapsedRealtimeUncertaintyNanos),
            "clockObservationAgeMs" to time(value.clockObservationAgeMs),
            "hardwareClockDiscontinuityCount" to (value.hardwareClockDiscontinuityCount?.takeIf { it >= 0 }?.toString() ?: "null"),
            "hardwareClockDiscontinuityChanged" to (value.hardwareClockDiscontinuityChanged?.toString() ?: "null"),
            "adrValidRatio" to number(value.adrValidRatio,true),
            "adrResetRatio" to number(value.adrResetRatio,true),
            "adrCycleSlipRatio" to number(value.adrCycleSlipRatio,true),
            "adrUsableRatio" to number(value.adrUsableRatio,true))
        val body=fields.entries.joinToString(",") { "\"${it.key}\":${it.value}" }
        val line="{\"version\":1,\"instanceToken\":\"$instanceToken\",\"sessionToken\":\"$token\",\"registration\":$registration,"+
            "\"loggedAtElapsedNanos\":$loggedAtElapsedNanos,\"state\":\"${value.state}\",$body,"+
            "\"capabilitySummaryOnly\":true,\"rawMeasurementsPreserved\":false,"+
            "\"positionAccuracyVerified\":false,\"certifiesLocationObservation\":false,\"positionModified\":false}\n"
        val bytes=line.toByteArray(Charsets.UTF_8);check(bytes.size<=maxBytes)
        val parent=checkNotNull(file.parentFile);check(parent.isDirectory || parent.mkdirs())
        val previous=File(parent,"${file.name}.previous")
        if (file.length()>maxBytes) check(file.delete())
        if (previous.length()>maxBytes) check(previous.delete())
        if (file.length()>maxBytes-bytes.size) { check(!previous.exists() || previous.delete());check(file.renameTo(previous)) }
        file.appendBytes(bytes);true
    }.getOrDefault(false)
}
