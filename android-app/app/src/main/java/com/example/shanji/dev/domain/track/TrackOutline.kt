package com.example.shanji.dev.domain.track

import kotlin.math.cos

/** A point normalized into the unit square for drawing a local track outline. */
data class NormalizedTrackPoint(val x: Float, val y: Float)

/** One non-empty display fragment. Separate values must be drawn as separate paths. */
data class TrackOutlineSegment(val points: List<NormalizedTrackPoint>)

data class TrackOutline(
    val segments: List<TrackOutlineSegment>,
    val sourcePointCount: Int,
    val displayPointCount: Int,
    val elevationProfile: ElevationProfile? = null,
    val sourceSegmentCount: Int = segments.size,
    val discontinuityCount: Int = 0,
    val recoveryUnconfirmedPointCount: Int = 0,
    val recoveryDisplayUnavailable: Boolean = false,
    val recordedDistanceAudit: RecordedDistanceAudit? = null,
)

/** Builds a bounded local outline from WGS84; normalized drawing values never replace source coordinates. */
object TrackOutlineBuilder {
    const val DEFAULT_MAX_DISPLAY_POINTS = 512

    /**
     * Local equirectangular drawing uses the bounds' middle latitude as the standard parallel:
     * east = longitude delta * cos(middle latitude), north = latitude delta, with one shared scale.
     * This is a local shape approximation, not a surveying projection or navigation coordinate.
     * x increases east and y increases south (Canvas direction). Shorter bounds remain centered.
     * Every non-empty segment keeps its endpoints; that required endpoint count can exceed the cap.
     */
    fun build(track: Track, maxDisplayPoints: Int = DEFAULT_MAX_DISPLAY_POINTS, includeElevation: Boolean = false,
              breakBefore: (TrackPoint, TrackPoint) -> Boolean = MapDisplayTrackBuilder::wallClockBreak): TrackOutline {
        require(maxDisplayPoints > 0) { "maxDisplayPoints must be positive" }

        val sourcePointCount = track.segments.sumOf { it.points.size }
        if (sourcePointCount == 0) return TrackOutline(emptyList(), 0, 0)

        var minLatitude = Double.POSITIVE_INFINITY
        var maxLatitude = Double.NEGATIVE_INFINITY
        var minLongitude = Double.POSITIVE_INFINITY
        var maxLongitude = Double.NEGATIVE_INFINITY
        for (segment in track.segments) {
            for (point in segment.points) {
                val coordinate = point.coordinate
                minLatitude = minOf(minLatitude, coordinate.latitudeDeg)
                maxLatitude = maxOf(maxLatitude, coordinate.latitudeDeg)
                minLongitude = minOf(minLongitude, coordinate.longitudeDeg)
                maxLongitude = maxOf(maxLongitude, coordinate.longitudeDeg)
            }
        }

        val (displaySource, breaks) = MapDisplayTrackBuilder.splitForDisplay(track, breakBefore)
        val nonEmptySegments = displaySource.segments.filter { it.points.isNotEmpty() }
        val endpointFloor = nonEmptySegments.sumOf { minOf(it.points.size, 2) }
        val displayBudget = maxOf(maxDisplayPoints, endpointFloor).coerceAtMost(sourcePointCount)
        val totalInteriorPoints = nonEmptySegments.sumOf { maxOf(0, it.points.size - 2).toLong() }
        val interiorBudget = (displayBudget - endpointFloor).toLong().coerceAtMost(totalInteriorPoints)
        val interiorAllocations = allocateInteriorPoints(nonEmptySegments, totalInteriorPoints, interiorBudget)

        val longitudeCenter = (minLongitude + maxLongitude) / 2.0
        val latitudeCenter = (minLatitude + maxLatitude) / 2.0
        // At an exact pole longitude cannot separate positions; suppress floating cos(pi/2) residue.
        val longitudeScale = if (latitudeCenter == 90.0 || latitudeCenter == -90.0) 0.0
            else cos(Math.toRadians(latitudeCenter))
        val scale = maxOf((maxLongitude - minLongitude) * longitudeScale, maxLatitude - minLatitude)

        val outlineSegments = nonEmptySegments.mapIndexed { segmentIndex, segment ->
            val selectedIndices = DisplayPointSelector.select(segment.points, interiorAllocations[segmentIndex])
            TrackOutlineSegment(selectedIndices.map { pointIndex ->
                val coordinate = segment.points[pointIndex].coordinate
                if (scale == 0.0) {
                    NormalizedTrackPoint(0.5f, 0.5f)
                } else {
                    val x = 0.5 + (coordinate.longitudeDeg - longitudeCenter) * longitudeScale / scale
                    val y = 0.5 - (coordinate.latitudeDeg - latitudeCenter) / scale
                    NormalizedTrackPoint(x.toFloat().coerceIn(0f, 1f), y.toFloat().coerceIn(0f, 1f))
                }
            })
        }
        val displayPointCount = outlineSegments.sumOf { it.points.size }
        return TrackOutline(outlineSegments, sourcePointCount, displayPointCount,
            if (includeElevation) ElevationProfileBuilder.build(track) else null,
            sourceSegmentCount = track.segments.count { it.points.isNotEmpty() },
            discontinuityCount = breaks)
    }

    private fun allocateInteriorPoints(
        segments: List<TrackSegment>,
        totalInteriorPoints: Long,
        interiorBudget: Long,
    ): IntArray {
        val allocations = IntArray(segments.size)
        if (totalInteriorPoints == 0L || interiorBudget == 0L) return allocations

        val remainders = ArrayList<Pair<Int, Long>>(segments.size)
        var allocated = 0L
        segments.forEachIndexed { index, segment ->
            val interiorCount = maxOf(0, segment.points.size - 2).toLong()
            val numerator = interiorCount * interiorBudget
            val baseAllocation = numerator / totalInteriorPoints
            allocations[index] = baseAllocation.toInt()
            allocated += baseAllocation
            remainders += index to (numerator % totalInteriorPoints)
        }

        val remaining = (interiorBudget - allocated).toInt()
        remainders.sortedWith(compareByDescending<Pair<Int, Long>> { it.second }.thenBy { it.first })
            .take(remaining)
            .forEach { (index, _) -> allocations[index]++ }
        return allocations
    }

}
