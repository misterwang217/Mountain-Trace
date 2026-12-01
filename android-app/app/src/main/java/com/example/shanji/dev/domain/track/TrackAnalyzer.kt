package com.example.shanji.dev.domain.track

import java.time.Duration
import java.time.Instant
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class TrackAnalyzer {
    fun analyze(
        track: Track,
        parameters: AnalyzerParameters = AnalyzerParameters(),
        control: WorkControl = WorkControl(),
    ): TrackSummary {
        control.checkCancelled()
        val points = track.segments.flatMap { it.points }
        val flags = track.qualityFlags.toMutableSet()
        val metrics = linkedMapOf<String, Metric>()
        val json = parameters.canonicalJson()
        if (points.isEmpty()) {
            metricUnits.forEach { (name, unit) -> metrics[name] = Metric.missing(unit, "insufficient_points", "no_points", 0.0) }
            return summary(track, json, SummaryStatus.UNAVAILABLE, metrics, 0.0, 0.0, flags)
        }
        var distance = 0.0
        var movingSeconds = 0.0
        var nonMonotonic = false
        var zeroDurationDisplacement = false
        var previousGlobalTime: Instant? = null
        var visited = 0
        for (segment in track.segments) {
            var previous: TrackPoint? = null
            for (point in segment.points) {
                control.checkCancelled()
                point.recordedAt?.let { current ->
                    if (previousGlobalTime?.let { current < it } == true) nonMonotonic = true
                    previousGlobalTime = current
                }
                previous?.let { start ->
                    val edge = distanceM(start.coordinate, point.coordinate, parameters.distanceEarthRadiusM)
                    distance += edge
                    if (start.recordedAt != null && point.recordedAt != null) {
                        val seconds = secondsBetween(start.recordedAt, point.recordedAt)
                        if (seconds == 0.0 && edge > 0) zeroDurationDisplacement = true
                        if (seconds > 0) {
                            val speed = edge / seconds
                            if (speed >= parameters.movingSpeedThresholdMps) movingSeconds += seconds
                            if (speed > parameters.implausibleSpeedThresholdMps) flags += "IMPLAUSIBLE_SPEED"
                        }
                    }
                }
                previous = point
                visited++
                if (visited % 256 == 0) control.onProgress(WorkPhase.ANALYZE, visited)
            }
        }
        if (nonMonotonic) flags += "NON_MONOTONIC_TIME"
        if (zeroDurationDisplacement) flags += "ZERO_DURATION_WITH_DISPLACEMENT"
        metrics["distance"] = Metric.known(distance, "m", 1.0)
        val timeCoverage = points.count { it.recordedAt != null }.toDouble() / points.size
        val timeFailure = when {
            timeCoverage < 1.0 -> if (points.any { it.timeStatus == SourceStatus.SOURCE_INVALID })
                "source_invalid" to "one_or_more_invalid_timestamps" else "incomplete_source" to "one_or_more_timestamps_missing"
            nonMonotonic -> "non_monotonic_time" to "source_order_contains_time_reversal"
            else -> null
        }
        val total = if (timeFailure != null) Metric.missing("s", timeFailure.first, timeFailure.second, timeCoverage)
            else Metric.known(secondsBetween(checkNotNull(points.first().recordedAt), checkNotNull(points.last().recordedAt)), "s", 1.0)
        val moving = when {
            timeFailure != null -> Metric.missing("s", timeFailure.first, timeFailure.second, timeCoverage)
            zeroDurationDisplacement -> Metric.missing("s", "source_invalid", "displacement_with_zero_duration", timeCoverage)
            else -> Metric.known(movingSeconds, "s", 1.0)
        }
        metrics["total_time"] = total
        metrics["moving_time"] = moving
        metrics["average_moving_speed"] = speedMetric(distance, moving)
        metrics["average_elapsed_speed"] = speedMetric(distance, total)

        val elevations = points.mapNotNull { it.elevationM }
        val elevationCoverage = elevations.size.toDouble() / points.size
        val invalidElevation = points.any { it.elevationStatus == SourceStatus.SOURCE_INVALID }
        if (elevations.isEmpty()) {
            val missing = Metric.missing("m", if (invalidElevation) "source_invalid" else "source_missing", "no_valid_elevation_samples", 0.0)
            metrics["minimum_altitude"] = missing
            metrics["maximum_altitude"] = missing
        } else {
            val quality = if (elevationCoverage == 1.0) "ok" else "partial"
            metrics["minimum_altitude"] = Metric.known(elevations.min(), "m", elevationCoverage, quality)
            metrics["maximum_altitude"] = Metric.known(elevations.max(), "m", elevationCoverage, quality)
        }
        metrics["elevation_gain"] = if (elevationCoverage < 1.0) {
            Metric.missing("m", if (invalidElevation) "source_invalid" else "incomplete_source",
                "complete_elevation_coverage_required", elevationCoverage)
        } else {
            var gain = 0.0
            for (segment in track.segments) {
                val values = segment.points.map { checkNotNull(it.elevationM) }
                if (values.isEmpty()) continue
                var anchor = values.first()
                for (i in 1 until values.size) {
                    control.checkCancelled()
                    val value = if (parameters.elevationMedianWindow == 3 && i < values.lastIndex) {
                        listOf(values[i - 1], values[i], values[i + 1]).sorted()[1]
                    } else values[i]
                    val delta = value - anchor
                    if (delta >= parameters.elevationGainDeadbandM) { gain += delta; anchor = value }
                    else if (delta <= -parameters.elevationGainDeadbandM) anchor = value
                }
            }
            Metric.known(gain, "m", 1.0)
        }
        control.checkCancelled()
        control.onProgress(WorkPhase.ANALYZE, points.size)
        val status = if (metrics.values.all { it.status == MetricStatus.KNOWN }) SummaryStatus.USABLE else SummaryStatus.PARTIAL
        return summary(track, json, status, metrics, timeCoverage, elevationCoverage, flags)
    }

    private fun summary(track: Track, json: String, status: SummaryStatus, metrics: Map<String, Metric>,
        timeCoverage: Double, elevationCoverage: Double, flags: Set<String>) = TrackSummary(
        track.sourceSha256, track.parserVersion, track.contractVersion, json, sha256(json.toByteArray(Charsets.UTF_8)),
        status, metrics.toMap(), track.pointCount, track.segments.size, track.sourceTrackCount,
        timeCoverage, elevationCoverage, flags.toSet(),
    )

    private fun speedMetric(distance: Double, duration: Metric): Metric {
        val seconds = duration.value ?: return Metric.missing("m/s", checkNotNull(duration.missingReason),
            duration.missingDetail.orEmpty(), duration.coverageRatio)
        if (seconds == 0.0 && distance > 0.0) return Metric.missing("m/s", "zero_denominator", "duration_is_zero")
        return Metric.known(if (seconds == 0.0) 0.0 else distance / seconds, "m/s", duration.coverageRatio)
    }

    private fun secondsBetween(first: Instant, last: Instant): Double {
        val duration = Duration.between(first, last)
        return duration.seconds.toDouble() + duration.nano / 1_000_000_000.0
    }

    companion object {
        private val metricUnits = linkedMapOf("distance" to "m", "total_time" to "s", "moving_time" to "s",
            "average_moving_speed" to "m/s", "average_elapsed_speed" to "m/s", "minimum_altitude" to "m",
            "maximum_altitude" to "m", "elevation_gain" to "m")

        fun distanceM(a: Wgs84Coordinate, b: Wgs84Coordinate, radiusM: Double = 6_371_008.8): Double {
            val lat1 = Math.toRadians(a.latitudeDeg)
            val lat2 = Math.toRadians(b.latitudeDeg)
            val halfLat = sin((lat2 - lat1) / 2)
            val halfLon = sin(Math.toRadians(b.longitudeDeg - a.longitudeDeg) / 2)
            val h = halfLat * halfLat + cos(lat1) * cos(lat2) * halfLon * halfLon
            return 2 * radiusM * asin(sqrt(h.coerceIn(0.0, 1.0)))
        }
    }
}
