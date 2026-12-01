package com.example.shanji.dev.domain.track

/** New recording finalization only. Previously saved summaries and ordinary imports are untouched. */
const val RECORDED_ELEVATION_ANALYZER_VERSION = "recorded-track/turning-point-3m-4"
const val RECORDED_PRESSURE_ANALYZER_VERSION = "recorded-track/barometric-3m-1"

fun analyzeRecordedTrack(track: Track): TrackSummary {
    val original = TrackAnalyzer().analyze(track)
    val analysis = RouteElevationAnalysis.build(track)
    // Preserve the summary contract: missing altitude must not become a complete climb total.
    val gain = if (!analysis.usesBarometricElevation && original.elevationCoverage < 1.0) original.metrics.getValue("elevation_gain") else {
        val metrics = analysis.metrics(analysis.window(0.0, ElevationRange.FULL))
        if (!analysis.usesBarometricElevation && analysis.knownElevationCount < track.pointCount) {
            Metric.missing("m", "source_invalid", "out_of_range_elevation_samples",
                analysis.knownElevationCount.toDouble() / track.pointCount)
        } else {
            metrics.ascentM?.let { Metric.known(it, "m", 1.0, "estimated") }
                ?: Metric.missing("m", "insufficient_points", "no_positive_length_elevation_edges", 1.0)
        }
    }
    val metrics = original.metrics + ("elevation_gain" to gain)
    return original.copy(
        analyzerVersion = if (analysis.usesBarometricElevation) RECORDED_PRESSURE_ANALYZER_VERSION else RECORDED_ELEVATION_ANALYZER_VERSION,
        qualityFlags = original.qualityFlags + when {
            analysis.usesBarometricElevation -> setOf(BAROMETRIC_ELEVATION_FLAG)
            track.segments.any { s -> s.points.any { it.pressureHpa != null } } -> setOf(PRESSURE_FALLBACK_FLAG)
            else -> emptySet()
        },
        metrics = metrics,
        status = when {
            original.status == SummaryStatus.UNAVAILABLE -> SummaryStatus.UNAVAILABLE
            metrics.values.all { it.status == MetricStatus.KNOWN } -> SummaryStatus.USABLE
            else -> SummaryStatus.PARTIAL
        },
    )
}
