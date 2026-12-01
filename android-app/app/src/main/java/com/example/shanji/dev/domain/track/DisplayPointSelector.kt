package com.example.shanji.dev.domain.track

import kotlin.math.abs

/** Presentation-only triangle-area buckets, not a geographic error bound or a GPS filter. */
internal object DisplayPointSelector {
    fun select(points: List<TrackPoint>, interiorCountToKeep: Int): List<Int> {
        val available = maxOf(0, points.size - 2)
        require(interiorCountToKeep in 0..available)
        if (interiorCountToKeep == available) return points.indices.toList()
        if (interiorCountToKeep == 0) return listOf(0, points.lastIndex)

        val origin = points.first().coordinate
        // Short longitude differences avoid a discontinuity for local routes crossing ±180°.
        // Global journeys exceeding a half-turn are outside this local display heuristic.
        fun x(index: Int): Double =
            (points[index].coordinate.longitudeDeg - origin.longitudeDeg + 540.0) % 360.0 - 180.0
        fun y(index: Int): Double = points[index].coordinate.latitudeDeg - origin.latitudeDeg
        fun boundary(bucket: Int): Int = 1 + (bucket.toLong() * available / interiorCountToKeep).toInt()

        val selected = ArrayList<Int>(interiorCountToKeep + 2)
        selected += 0
        var previous = 0
        for (bucket in 0 until interiorCountToKeep) {
            val start = boundary(bucket)
            val end = boundary(bucket + 1)
            val nextEnd = if (bucket + 1 < interiorCountToKeep) boundary(bucket + 2) else points.size
            var nextX = 0.0
            var nextY = 0.0
            for (index in end until nextEnd) {
                nextX += x(index)
                nextY += y(index)
            }
            nextX /= nextEnd - end
            nextY /= nextEnd - end
            val previousX = x(previous)
            val previousY = y(previous)
            var best = start
            var bestArea = -1.0
            var bestDistance = -1.0
            for (index in start until end) {
                val dx = x(index) - previousX
                val dy = y(index) - previousY
                val area = abs((previousX - nextX) * dy - dx * (previousY - nextY))
                val distance = dx * dx + dy * dy
                // Closed loops and collinear buckets can have zero area; keep their extent.
                // Exact ties retain the earliest source index, making repeated points stable.
                if (area > bestArea || (area == bestArea && distance > bestDistance)) {
                    best = index
                    bestArea = area
                    bestDistance = distance
                }
            }
            selected += best
            previous = best
        }
        selected += points.lastIndex
        return selected
    }
}
