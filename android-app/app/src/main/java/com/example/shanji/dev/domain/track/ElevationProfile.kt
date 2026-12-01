package com.example.shanji.dev.domain.track

data class ElevationProfile(
    val segments: List<List<NormalizedTrackPoint>>,
    val minimumM: Double?,
    val maximumM: Double?,
    val knownPointCount: Int,
    val sourcePointCount: Int,
) {
    val displayPointCount: Int get() = segments.sumOf { it.size }
}

/** Read-only preview indexed by source point order, not distance or time. */
object ElevationProfileBuilder {
    const val MAX_DISPLAY_POINTS = 512

    fun build(track: Track): ElevationProfile {
        val count = track.pointCount
        var minimum: Double? = null
        var maximum: Double? = null
        var minimumIndex = -1
        var maximumIndex = -1
        val knownIndices = mutableListOf<Int>()
        val runEndpoints = linkedSetOf<Int>()
        var runStart = -1
        var runEnd = -1
        fun finishSourceRun() {
            if (runStart >= 0) {
                runEndpoints += runStart
                runEndpoints += runEnd
            }
            runStart = -1
        }
        var index = 0
        track.segments.forEach { segment ->
            segment.points.forEach { point ->
                val value = point.elevationM
                if (value == null) finishSourceRun() else {
                    knownIndices += index
                    if (runStart < 0) runStart = index
                    runEnd = index
                    if (minimum == null || value < minimum!!) { minimum = value; minimumIndex = index }
                    if (maximum == null || value > maximum!!) { maximum = value; maximumIndex = index }
                }
                index++
            }
            finishSourceRun()
        }
        val known = knownIndices.size
        if (known == 0) return ElevationProfile(emptyList(), null, null, 0, count)
        val low = minimum!!
        val high = maximum!!
        val selected = if (known <= MAX_DISPLAY_POINTS) knownIndices.toSet() else {
            val required = runEndpoints.apply { add(minimumIndex); add(maximumIndex) }
            // If fragmentation alone exceeds the hard cap, retain extrema and sample known
            // points. Never bridge missing altitudes or source segments to make them fit.
            val retained = if (required.size <= MAX_DISPLAY_POINTS) required
                else linkedSetOf(minimumIndex, maximumIndex)
            val candidates = knownIndices.filter { it !in retained }
            val budget = minOf(MAX_DISPLAY_POINTS - retained.size, candidates.size)
            for (sample in 1..budget) {
                val rank = (sample.toLong() * (candidates.size + 1L) / (budget + 1L)).toInt() - 1
                retained += candidates[rank]
            }
            retained
        }
        val paths = mutableListOf<List<NormalizedTrackPoint>>()
        var path = mutableListOf<NormalizedTrackPoint>()
        fun finishRun() { if (path.isNotEmpty()) paths += path; path = mutableListOf() }
        index = 0
        track.segments.forEach { segment ->
            finishRun()
            segment.points.forEach { point ->
                val altitude = point.elevationM
                if (altitude == null) finishRun()
                else if (index in selected) {
                    // Divide first to avoid overflow for extreme but finite source values.
                    val range = high / 2 - low / 2
                    val y = if (range == 0.0) 0.5 else 1 - (altitude / 2 - low / 2) / range
                    path += NormalizedTrackPoint(
                        if (count <= 1) 0.5f else index.toFloat() / (count - 1),
                        y.toFloat().coerceIn(0f, 1f),
                    )
                }
                index++
            }
        }
        finishRun()
        return ElevationProfile(paths, low, high, known, count)
    }
}
