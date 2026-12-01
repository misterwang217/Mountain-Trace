package com.example.shanji.dev.domain.track

import java.time.Duration

/** A presentation-only WGS84 copy; its sampled points must not be used for route statistics. */
data class MapDisplayTrack(
    val segments: List<List<Wgs84Coordinate>>,
    val sourcePointCount: Int,
    val displayPointCount: Int,
    val discontinuityCount: Int = 0,
    val recoveryUnconfirmedPointCount: Int = 0,
    val recoveryDisplayUnavailable: Boolean = false,
    val recordedDistanceAudit: RecordedDistanceAudit? = null,
)

object MapDisplayTrackBuilder {
    const val DEFAULT_MAX_DISPLAY_POINTS = 2_000
    const val MAX_CONTINUOUS_INTERVAL_SECONDS = 30L

    /** Unknown GPX times retain their existing presentation; they cannot certify continuity. */
    internal fun wallClockBreak(a: TrackPoint, b: TrackPoint): Boolean {
        val from = a.recordedAt ?: return false
        val to = b.recordedAt ?: return false
        return !to.isAfter(from) || Duration.between(from, to) > Duration.ofSeconds(MAX_CONTINUOUS_INTERVAL_SECONDS)
    }

    internal fun splitForDisplay(track: Track, breakBefore: (TrackPoint, TrackPoint) -> Boolean): Pair<Track, Int> {
        var breaks = 0
        val segments = track.segments.flatMap { segment ->
            if (segment.points.isEmpty()) listOf(segment) else {
                val parts = mutableListOf<TrackSegment>()
                var start = 0
                for (i in 1 until segment.points.size) {
                    if (breakBefore(segment.points[i - 1], segment.points[i])) {
                        parts += segment.copy(points = segment.points.subList(start, i))
                        start = i
                        breaks++
                    }
                }
                parts += segment.copy(points = segment.points.subList(start, segment.points.size))
                parts
            }
        }
        return track.copy(segments = segments) to breaks
    }

    /** Returns no SDK track only when preserving every endpoint exceeds the display budget. */
    fun buildOrNull(track: Track, maxDisplayPoints: Int = DEFAULT_MAX_DISPLAY_POINTS,
                    breakBefore: (TrackPoint, TrackPoint) -> Boolean = ::wallClockBreak): MapDisplayTrack? {
        require(maxDisplayPoints > 0) { "maxDisplayPoints must be positive" }
        val (displaySource, breaks) = splitForDisplay(track, breakBefore)
        val endpointCount = displaySource.segments.sumOf { minOf(it.points.size, 2) }
        return if (endpointCount > minOf(maxDisplayPoints, DEFAULT_MAX_DISPLAY_POINTS)) null
        else buildContinuous(displaySource, maxDisplayPoints).copy(discontinuityCount = breaks)
    }

    /** Keeps source segments separate and samples only for display, without changing coordinates. */
    fun build(track: Track, maxDisplayPoints: Int = DEFAULT_MAX_DISPLAY_POINTS): MapDisplayTrack {
        val (displaySource, breaks) = splitForDisplay(track, ::wallClockBreak)
        return buildContinuous(displaySource, maxDisplayPoints).copy(discontinuityCount = breaks)
    }

    private fun buildContinuous(track: Track, maxDisplayPoints: Int): MapDisplayTrack {
        require(maxDisplayPoints > 0) { "maxDisplayPoints must be positive" }
        val displayLimit = minOf(maxDisplayPoints, DEFAULT_MAX_DISPLAY_POINTS)

        val sourcePointCount = track.segments.sumOf { it.points.size }
        if (sourcePointCount == 0) return MapDisplayTrack(emptyList(), 0, 0)

        val nonEmptySegments = track.segments.filter { it.points.isNotEmpty() }
        val endpointCount = nonEmptySegments.sumOf { minOf(it.points.size, 2) }
        require(endpointCount <= displayLimit) {
            "maxDisplayPoints=$displayLimit cannot preserve endpoints for " +
                "${nonEmptySegments.size} non-empty segments"
        }

        val totalInteriorPoints = nonEmptySegments.sumOf { maxOf(0, it.points.size - 2).toLong() }
        val displayBudget = minOf(displayLimit, sourcePointCount)
        val interiorBudget = (displayBudget - endpointCount).toLong().coerceAtMost(totalInteriorPoints)
        val interiorAllocations = allocateInteriorPoints(nonEmptySegments, totalInteriorPoints, interiorBudget)

        val displaySegments = nonEmptySegments.mapIndexed { index, segment ->
            val selectedIndices = DisplayPointSelector.select(segment.points, interiorAllocations[index])
            selectedIndices.map { segment.points[it].coordinate }
        }
        val displayPointCount = displaySegments.sumOf { it.size }
        check(displayPointCount <= displayLimit)
        return MapDisplayTrack(displaySegments, sourcePointCount, displayPointCount)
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
