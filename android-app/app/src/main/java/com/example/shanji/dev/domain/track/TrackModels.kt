package com.example.shanji.dev.domain.track

import java.security.MessageDigest
import java.time.Instant

const val TRACK_CONTRACT_VERSION = "track-contract/1.0.0-draft"
const val PARSER_VERSION = "gpx-parser/kotlin-0.1-draft"
const val ANALYZER_VERSION = "track-analyzer/kotlin-0.1-draft"
const val PARAMETER_SET_VERSION = "track-parameters/1.0.0-draft"

enum class CoordinateSystem { WGS84, GCJ02, UNKNOWN }
enum class SourceStatus { KNOWN, SOURCE_MISSING, SOURCE_INVALID }

data class Wgs84Coordinate(val latitudeDeg: Double, val longitudeDeg: Double) {
    init {
        require(latitudeDeg.isFinite() && latitudeDeg in -90.0..90.0)
        require(longitudeDeg.isFinite() && longitudeDeg in -180.0..180.0)
    }
}

data class TrackPoint(
    val sourceOrder: Int,
    val trackIndex: Int,
    val segmentIndex: Int,
    val pointIndex: Int,
    val coordinate: Wgs84Coordinate,
    val elevationM: Double?,
    val elevationStatus: SourceStatus,
    val recordedAt: Instant?,
    val timeRaw: String?,
    val timeStatus: SourceStatus,
    val qualityFlags: Set<String> = emptySet(),
    val pressureHpa: Double? = null,
) {
    init {
        require(sourceOrder >= 0 && trackIndex >= 0 && segmentIndex >= 0 && pointIndex >= 0)
        require(elevationM == null || elevationM.isFinite())
        require((elevationM != null) == (elevationStatus == SourceStatus.KNOWN))
        require((recordedAt != null) == (timeStatus == SourceStatus.KNOWN))
    }
}

data class TrackSegment(
    val trackIndex: Int,
    val segmentIndex: Int,
    val sourceOrder: Int,
    val points: List<TrackPoint>,
)

data class Track(
    val sourceSha256: String,
    val originalName: String?,
    val segments: List<TrackSegment>,
    val sourceTrackCount: Int,
    val qualityFlags: Set<String>,
    val contractVersion: String = TRACK_CONTRACT_VERSION,
    val parserVersion: String = PARSER_VERSION,
) {
    val pointCount: Int get() = segments.sumOf { it.points.size }
    val sourceCrs: CoordinateSystem get() = CoordinateSystem.WGS84
}

data class ImportReceipt(
    val sourceSha256: String,
    val sourceByteSize: Int,
    val pointCount: Int,
    val segmentCount: Int,
    val sourceTrackCount: Int,
    val warnings: Set<String>,
    val contractVersion: String = "gpx-import/1.0.0-draft",
    val parserVersion: String = PARSER_VERSION,
) {
    val idempotencyKey: String get() = "personal_local:gpx:$sourceSha256:$sourceByteSize"
    val repositoryLookupRequired: Boolean get() = true
}

data class ParseResult(val track: Track, val receipt: ImportReceipt)

enum class GpxErrorCode {
    EMPTY_FILE, FILE_TOO_LARGE, UNSUPPORTED_ENCODING, UNSAFE_XML,
    COORDINATE_UNRESOLVED, MALFORMED_XML, UNSUPPORTED_GPX_VERSION,
    TRACK_LIMIT_EXCEEDED, SEGMENT_LIMIT_EXCEEDED, POINT_LIMIT_EXCEEDED,
    INVALID_COORDINATE, NO_TRACK_POINTS, XML_DEPTH_EXCEEDED,
}

class GpxException(val code: GpxErrorCode, val stage: String = "parse") :
    Exception("GPX rejected: ${code.name} ($stage)")

data class ImportLimits(
    val maxFileBytes: Int = 20 * 1024 * 1024,
    val maxPoints: Int = 250_000,
    val maxTracks: Int = 128,
    val maxSegments: Int = 4_096,
    val maxXmlDepth: Int = 64,
) {
    init { require(maxFileBytes > 0 && maxPoints > 0 && maxTracks > 0 && maxSegments > 0 && maxXmlDepth > 0) }
}

enum class WorkPhase { READ, PARSE, ANALYZE }

/** The caller runs work off the UI thread and supplies cancellation/progress callbacks. */
data class WorkControl(
    val checkCancelled: () -> Unit = {},
    val onProgress: (WorkPhase, Int) -> Unit = { _, _ -> },
)

enum class MetricStatus { KNOWN, MISSING }
enum class SummaryStatus { USABLE, PARTIAL, UNAVAILABLE, CALCULATION_FAILED }

data class Metric(
    val value: Double?,
    val unit: String,
    val status: MetricStatus,
    val missingReason: String? = null,
    val missingDetail: String? = null,
    val quality: String = "ok",
    val coverageRatio: Double? = null,
) {
    init {
        require(value == null || value.isFinite())
        require(coverageRatio == null || coverageRatio.isFinite() && coverageRatio in 0.0..1.0)
        require((status == MetricStatus.KNOWN && value != null && missingReason == null) ||
            (status == MetricStatus.MISSING && value == null && !missingReason.isNullOrBlank()))
    }

    companion object {
        fun known(value: Double, unit: String, coverage: Double? = null, quality: String = "ok") =
            Metric(value, unit, MetricStatus.KNOWN, quality = quality, coverageRatio = coverage)
        fun missing(unit: String, reason: String, detail: String, coverage: Double? = null) =
            Metric(null, unit, MetricStatus.MISSING, reason, detail, "unknown", coverage)
    }
}

data class AnalyzerParameters(
    val movingSpeedThresholdMps: Double = 0.5,
    val implausibleSpeedThresholdMps: Double = 15.0,
    val elevationMedianWindow: Int = 3,
    val elevationGainDeadbandM: Double = 3.0,
    val distanceEarthRadiusM: Double = 6_371_008.8,
) {
    init {
        require(movingSpeedThresholdMps.isFinite() && movingSpeedThresholdMps >= 0)
        require(implausibleSpeedThresholdMps.isFinite() && implausibleSpeedThresholdMps > 0)
        require(elevationMedianWindow == 1 || elevationMedianWindow == 3)
        require(elevationGainDeadbandM.isFinite() && elevationGainDeadbandM >= 0)
        require(distanceEarthRadiusM.isFinite() && distanceEarthRadiusM > 0)
    }

    // Fixed key order, locale-independent numbers and UTF-8; changing this format requires a version.
    fun canonicalJson(): String = "{\"distance_earth_radius_m\":$distanceEarthRadiusM," +
        "\"elevation_gain_deadband_m\":$elevationGainDeadbandM," +
        "\"elevation_median_window\":$elevationMedianWindow," +
        "\"implausible_speed_threshold_mps\":$implausibleSpeedThresholdMps," +
        "\"moving_speed_threshold_mps\":$movingSpeedThresholdMps}"
}

data class TrackSummary(
    val inputSha256: String,
    val parserVersion: String,
    val trackContractVersion: String,
    val parametersJson: String,
    val parametersHash: String,
    val status: SummaryStatus,
    val metrics: Map<String, Metric>,
    val pointCount: Int,
    val segmentCount: Int,
    val sourceTrackCount: Int,
    val timeCoverage: Double,
    val elevationCoverage: Double,
    val qualityFlags: Set<String>,
    val analyzerVersion: String = ANALYZER_VERSION,
    val parameterSetVersion: String = PARAMETER_SET_VERSION,
)

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
