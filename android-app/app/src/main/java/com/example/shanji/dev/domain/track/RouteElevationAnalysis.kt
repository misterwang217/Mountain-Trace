package com.example.shanji.dev.domain.track

import kotlin.math.max
import kotlin.math.min
import kotlin.math.abs

enum class ElevationRange(val metres: Double?) {
    HALF_KM(500.0), ONE_KM(1_000.0), TWO_KM(2_000.0), FIVE_KM(5_000.0), FULL(null),
    HUNDRED_METRES(100.0), TWO_HUNDRED_METRES(200.0),
}

data class ElevationWindow(val startM: Double, val endM: Double) {
    val lengthM: Double get() = endM - startM
}

/** Segment ordinal and point index identify repeated geographical positions unambiguously. */
data class ElevationPosition(
    val segmentOrdinal: Int,
    val startPointIndex: Int,
    val fraction: Double,
    val distanceM: Double,
    val coordinate: Wgs84Coordinate,
    val rawElevationM: Double?,
    val calculationElevationM: Double?,
)

data class ElevationSample(
    val segmentOrdinal: Int,
    val pointIndex: Int,
    val distanceM: Double,
    val coordinate: Wgs84Coordinate,
    val rawElevationM: Double?,
    val calculationElevationM: Double?,
    /** Equal only inside the same uninterrupted usable altitude run. */
    val elevationRun: Int,
    val connectedToPrevious: Boolean,
    /** Unsmooth calculation source, independent of GPS heights retained for display. */
    val rawCalculationElevationM: Double? = rawElevationM,
)

data class ElevationGeometryEdge(val from: ElevationSample, val to: ElevationSample)

data class ElevationWindowMetrics(
    val lengthM: Double,
    val coveredDistanceM: Double,
    val ascentM: Double?,
    val descentM: Double?,
    /** Distance weighted mean absolute grade, on usable positive length edges only. */
    val meanAbsoluteGradePercent: Double?,
    val minimumRawElevationM: Double?,
    val maximumRawElevationM: Double?,
) {
    val coverageRatio: Double? get() = if (lengthM > 0) (coveredDistanceM / lengthM).coerceIn(0.0, 1.0) else null
}

/**
 * Read-only terrain analysis; never replaces recorded statistics or original source heights.
 * Build once off the UI thread. Position/window statistics are O(log n); display sampling is
 * bounded by the requested display budget. Missing/invalid heights and source segments split
 * altitude runs. Smoothing uses only neighbours in the same valid run. An isolated endpoint
 * spike is suppressed only for the estimated statistics; raw display heights are retained.
 */
class RouteElevationAnalysis private constructor(
    val samples: List<ElevationSample>,
    private val segmentOffsets: IntArray,
    private val segmentSizes: IntArray,
    val edges: List<Edge>,
    val suspectStartCount: Int,
    val usesBarometricElevation: Boolean,
) {
    data class Edge(val from: Int, val to: Int, val start: Double, val end: Double, val rise: Double?)
    val totalDistanceM: Double = samples.lastOrNull()?.distanceM ?: 0.0
    val knownElevationCount: Int = samples.count { it.rawElevationM != null }
    /** Breaks in source geometry; no elevation change across them is included in estimates. */
    val geometryBreakCount: Int = samples.drop(1).count { !it.connectedToPrevious }
    val geometryEdges: List<ElevationGeometryEdge> = edges.map { ElevationGeometryEdge(samples[it.from], samples[it.to]) }
    private val ascent = DoubleArray(edges.size + 1)
    private val descent = DoubleArray(edges.size + 1)
    private val coverage = DoubleArray(edges.size + 1)
    private val absoluteRise = DoubleArray(edges.size + 1)
    private val treeSize: Int
    private val minimumTree: IntArray
    private val maximumTree: IntArray

    private val calculationMinimumTree: IntArray
    private val calculationMaximumTree: IntArray

    init {
        val estimatedRise = hysteresisRises(samples, edges)
        edges.forEachIndexed { i, edge ->
            ascent[i + 1] = ascent[i] + max(estimatedRise[i], 0.0)
            descent[i + 1] = descent[i] + max(-estimatedRise[i], 0.0)
            absoluteRise[i + 1] = absoluteRise[i] + abs(edge.rise ?: 0.0)
            coverage[i + 1] = coverage[i] + if (edge.rise == null) 0.0 else edge.end - edge.start
        }
        var size = 1
        while (size < samples.size) size *= 2
        treeSize = size
        minimumTree = IntArray(size * 2) { -1 }
        maximumTree = IntArray(size * 2) { -1 }
        samples.forEachIndexed { i, sample -> if (sample.rawElevationM != null) {
            minimumTree[size + i] = i; maximumTree[size + i] = i
        } }
        for (i in size - 1 downTo 1) {
            minimumTree[i] = extremum(minimumTree[i * 2], minimumTree[i * 2 + 1], false)
            maximumTree[i] = extremum(maximumTree[i * 2], maximumTree[i * 2 + 1], true)
        }
        calculationMinimumTree = IntArray(size * 2) { -1 }
        calculationMaximumTree = IntArray(size * 2) { -1 }
        samples.forEachIndexed { i, sample -> if (sample.calculationElevationM != null) {
            calculationMinimumTree[size + i] = i; calculationMaximumTree[size + i] = i
        } }
        for (i in size - 1 downTo 1) {
            calculationMinimumTree[i] = extremum(calculationMinimumTree[i * 2], calculationMinimumTree[i * 2 + 1], false, true)
            calculationMaximumTree[i] = extremum(calculationMaximumTree[i * 2], calculationMaximumTree[i * 2 + 1], true, true)
        }
    }

    fun window(centerM: Double, range: ElevationRange): ElevationWindow {
        require(centerM.isFinite())
        val length = min(range.metres ?: totalDistanceM, totalDistanceM)
        val start = (centerM - length / 2).coerceIn(0.0, totalDistanceM - length)
        return ElevationWindow(start, start + length)
    }

    fun positionOnSegment(segmentOrdinal: Int, startPointIndex: Int, fraction: Double): ElevationPosition? {
        if (segmentOrdinal !in segmentOffsets.indices || !fraction.isFinite()) return null
        val count = segmentSizes[segmentOrdinal]
        if (startPointIndex !in 0 until count) return null
        val a = samples[segmentOffsets[segmentOrdinal] + startPointIndex]
        val b = if (startPointIndex + 1 < count) samples[segmentOffsets[segmentOrdinal] + startPointIndex + 1] else a
        val t = fraction.coerceIn(0.0, 1.0)
        if (b !== a && t == 1.0) return positionOnSegment(segmentOrdinal, startPointIndex + 1, 0.0)
        if (b !== a && !b.connectedToPrevious && t > 0.0 && t < 1.0) return null
        fun height(first: Double?, second: Double?): Double? = when {
            t == 0.0 -> first
            t == 1.0 -> second
            first != null && second != null -> first + (second - first) * t
            else -> null
        }
        // Shortest longitudinal interpolation also works for a route crossing the date line.
        val longitudeDelta = ((b.coordinate.longitudeDeg - a.coordinate.longitudeDeg + 540) % 360) - 180
        val longitude = ((a.coordinate.longitudeDeg + longitudeDelta * t + 540) % 360) - 180
        return ElevationPosition(segmentOrdinal, startPointIndex, t,
            a.distanceM + (b.distanceM - a.distanceM) * t,
            Wgs84Coordinate(a.coordinate.latitudeDeg + (b.coordinate.latitudeDeg - a.coordinate.latitudeDeg) * t, longitude),
            height(a.rawElevationM, b.rawElevationM), height(a.calculationElevationM, b.calculationElevationM))
    }

    /** At a shared segment boundary, distance alone selects the following segment. */
    fun positionAtDistance(distanceM: Double): ElevationPosition? {
        if (samples.isEmpty() || !distanceM.isFinite()) return null
        val d = distanceM.coerceIn(0.0, totalDistanceM)
        val index = (upperSample(d) - 1).coerceIn(0, samples.lastIndex)
        val sample = samples[index]
        val next = samples.getOrNull(index + 1)
        val t = if (next != null && next.connectedToPrevious && next.segmentOrdinal == sample.segmentOrdinal && next.distanceM > d)
            (d - sample.distanceM) / (next.distanceM - sample.distanceM) else 0.0
        return positionOnSegment(sample.segmentOrdinal, sample.pointIndex, t)
    }

    fun metrics(window: ElevationWindow): ElevationWindowMetrics {
        val w = checked(window)
        val covered = integral(w.endM, coverage) - integral(w.startM, coverage)
        val up = integral(w.endM, ascent) - integral(w.startM, ascent)
        val down = integral(w.endM, descent) - integral(w.startM, descent)
        val (lowIndex, highIndex) = extrema(lowerSample(w.startM), upperSample(w.endM))
        val heights = listOfNotNull(lowIndex.takeIf { it >= 0 }?.let { samples[it].rawElevationM },
            highIndex.takeIf { it >= 0 }?.let { samples[it].rawElevationM },
            positionAtDistance(w.startM)?.rawElevationM, positionAtDistance(w.endM)?.rawElevationM)
        return ElevationWindowMetrics(w.lengthM, covered.coerceAtLeast(0.0),
            if (covered > 0) up.coerceAtLeast(0.0) else null,
            if (covered > 0) down.coerceAtLeast(0.0) else null,
            if (covered > 0) (integral(w.endM, absoluteRise) - integral(w.startM, absoluteRise)).coerceAtLeast(0.0) / covered * 100 else null,
            heights.minOrNull(), heights.maxOrNull())
    }

    /** Source-selectable display sampling. O(budget * log n); never bridges missing heights or source runs. */
    fun profile(window: ElevationWindow, maxPoints: Int = 512, calculation: Boolean = false): List<List<ElevationPosition>> {
        require(maxPoints >= 4)
        val w = checked(window)
        val first = lowerSample(w.startM)
        val lastExclusive = upperSample(w.endM)
        val count = lastExclusive - first
        val selected = sortedSetOf<Int>()
        if (count > 0) {
            val (low, high) = extrema(first, lastExclusive, calculation)
            if (low >= 0) selected += low
            if (high >= 0) selected += high
            val boundaryCount = (if (lowerSample(w.startM) == upperSample(w.startM)) 1 else 0) +
                (if (lowerSample(w.endM) == upperSample(w.endM)) 1 else 0)
            val budget = min(count, maxPoints - 2 - boundaryCount)
            if (count <= budget) {
                repeat(count) { selected += first + it }
            } else {
                // Keep the endpoints and use the remaining display budget for local extrema.
                // Query the existing range tree rather than scanning the full track on drag.
                if (budget > 0) selected += first
                if (budget > 1) selected += lastExclusive - 1
                val buckets = (budget - 2).coerceAtLeast(0) / 2
                repeat(buckets) { bucket ->
                    val start = first + (bucket.toLong() * count / buckets).toInt()
                    val end = first + ((bucket + 1L) * count / buckets).toInt()
                    val (localLow, localHigh) = extrema(start, end, calculation)
                    if (localLow >= 0) selected += localLow
                    if (localHigh >= 0) selected += localHigh
                }
                if (budget > 2 && budget % 2 != 0) selected += first + count / 2
            }
        }
        val paths = mutableListOf<List<ElevationPosition>>()
        var path = mutableListOf<ElevationPosition>()
        var run = -1
        fun displayHeight(position: ElevationPosition) = if (calculation) position.calculationElevationM else position.rawElevationM
        fun append(position: ElevationPosition, newRun: Int) {
            if (displayHeight(position) == null || newRun != run) {
                if (path.isNotEmpty()) paths += path
                path = mutableListOf()
            }
            run = newRun
            if (displayHeight(position) != null && position != path.lastOrNull()) path += position
        }
        fun boundary(d: Double) {
            // Exact endpoints are already retained below; choosing by distance here could
            // prepend a different source segment at the same cumulative boundary distance.
            if (lowerSample(d) != upperSample(d)) return
            val p = positionAtDistance(d) ?: return
            val sample = samples[segmentOffsets[p.segmentOrdinal] + p.startPointIndex]
            append(p, sample.elevationRun)
        }
        boundary(w.startM)
        selected.forEach { i ->
            val sample = samples[i]
            append(positionOnSegment(sample.segmentOrdinal, sample.pointIndex, 0.0)!!, sample.elevationRun)
        }
        boundary(w.endM)
        if (path.isNotEmpty()) paths += path
        return paths
    }

    private fun checked(window: ElevationWindow): ElevationWindow {
        require(window.startM.isFinite() && window.endM.isFinite() && window.startM <= window.endM)
        return ElevationWindow(window.startM.coerceIn(0.0, totalDistanceM), window.endM.coerceIn(0.0, totalDistanceM))
    }
    private fun lowerSample(d: Double): Int = sampleBound(d, false)
    private fun upperSample(d: Double): Int = sampleBound(d, true)
    private fun sampleBound(d: Double, upper: Boolean): Int {
        var low = 0; var high = samples.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (samples[middle].distanceM < d || upper && samples[middle].distanceM == d) low = middle + 1 else high = middle
        }
        return low
    }
    private fun integral(d: Double, prefix: DoubleArray): Double {
        var low = 0; var high = edges.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (edges[middle].end <= d) low = middle + 1 else high = middle
        }
        if (low == edges.size) return prefix.last()
        val edge = edges[low]
        return prefix[low] + (prefix[low + 1] - prefix[low]) * ((d - edge.start) / (edge.end - edge.start)).coerceIn(0.0, 1.0)
    }
    private fun extremum(a: Int, b: Int, maximum: Boolean, calculation: Boolean = false): Int {
        if (a < 0) return b
        if (b < 0) return a
        val left = (if (calculation) samples[a].calculationElevationM else samples[a].rawElevationM)!!
        val right = (if (calculation) samples[b].calculationElevationM else samples[b].rawElevationM)!!
        return if (if (maximum) left >= right else left <= right) a else b
    }
    private fun extrema(start: Int, end: Int, calculation: Boolean = false): Pair<Int, Int> {
        var left = start + treeSize; var right = end + treeSize
        var low = -1; var high = -1
        fun add(index: Int) {
            low = extremum(low, (if (calculation) calculationMinimumTree else minimumTree)[index], false, calculation)
            high = extremum(high, (if (calculation) calculationMaximumTree else maximumTree)[index], true, calculation)
        }
        while (left < right) {
            if (left and 1 == 1) add(left++)
            if (right and 1 == 1) add(--right)
            left /= 2; right /= 2
        }
        return low to high
    }

    companion object {
        /** Minimum reversal for the derived estimate, not a claim about GPS accuracy. */
        const val ELEVATION_REVERSAL_M = 3.0

        /**
         * Confirm extrema only after a 3m excursion/reversal, retaining the full excursion.
         * Sub-threshold tails are held at the last extreme. Each independent positive-length
         * usable edge run is processed separately. Identical-height stationary duplicates may
         * preserve continuity; gaps or stationary altitude changes always split the run.
         * Allocate a confirmed excursion only when its running high/low advances, preserving
         * flat edges and suppressing small reversals. Clipped edges still integrate linearly;
         * windows remain additive without assigning the entire climb to its confirmation point.
         * Raw heights, smoothed point heights and the grade metric remain independent.
         */
        private fun hysteresisRises(samples: List<ElevationSample>, edges: List<Edge>): DoubleArray {
            val result = DoubleArray(edges.size)
            fun continuous(a: Edge, b: Edge): Boolean {
                if (a.to == b.from) return true
                val anchor = samples[a.to]
                // All omitted edges must be stationary, connected, and unchanged in both raw
                // and smoothed altitude. Checking only the endpoints could hide an excursion.
                return (a.to + 1..b.from).all { index ->
                    val sample = samples[index]
                    sample.connectedToPrevious && sample.segmentOrdinal == anchor.segmentOrdinal &&
                        sample.elevationRun == anchor.elevationRun && sample.distanceM == anchor.distanceM &&
                        sample.rawCalculationElevationM == anchor.rawCalculationElevationM &&
                        sample.calculationElevationM == anchor.calculationElevationM
                }
            }
            var begin = 0
            while (begin < edges.size) {
                if (edges[begin].rise == null) { begin++; continue }
                var end = begin + 1
                while (end < edges.size && edges[end].rise != null && continuous(edges[end - 1], edges[end])) end++
                val points = listOf(edges[begin].from) + (begin until end).map { edges[it].to }
                fun height(i: Int) = samples[points[i]].calculationElevationM!!
                val pivots = mutableListOf<Int>()
                var low = 0
                var high = 0
                var direction = 0
                var extreme = 0
                for (i in 1 until points.size) {
                    val z = height(i)
                    when (direction) {
                        0 -> {
                            if (z < height(low)) low = i
                            if (z > height(high)) high = i
                            if (z - height(low) >= ELEVATION_REVERSAL_M) {
                                pivots += low; direction = 1; extreme = i
                            } else if (height(high) - z >= ELEVATION_REVERSAL_M) {
                                pivots += high; direction = -1; extreme = i
                            }
                        }
                        1 -> if (z > height(extreme)) extreme = i
                            else if (height(extreme) - z >= ELEVATION_REVERSAL_M) {
                                pivots += extreme; direction = -1; extreme = i
                            }
                        -1 -> if (z < height(extreme)) extreme = i
                            else if (z - height(extreme) >= ELEVATION_REVERSAL_M) {
                                pivots += extreme; direction = 1; extreme = i
                            }
                    }
                }
                if (direction != 0) {
                    pivots += extreme
                    pivots.zipWithNext().forEach { (a, b) ->
                        val rising = height(b) > height(a)
                        var envelope = height(a)
                        for (i in a until b) {
                            val next = if (rising) max(envelope, height(i + 1)) else min(envelope, height(i + 1))
                            result[begin + i] = next - envelope
                            envelope = next
                        }
                    }
                }
                begin = end
            }
            return result
        }

        fun build(track: Track): RouteElevationAnalysis {
            val usePressure = track.pointCount > 1 && track.segments.all { segment ->
                segment.points.all { it.pressureHpa?.let { p -> p.isFinite() && p in 300.0..1100.0 } == true }
            }
            val samples = ArrayList<ElevationSample>(track.pointCount)
            val offsets = IntArray(track.segments.size)
            val sizes = IntArray(track.segments.size)
            var distance = 0.0
            var run = 0
            var suspectStarts = 0
            track.segments.forEachIndexed { segmentIndex, segment ->
                offsets[segmentIndex] = samples.size; sizes[segmentIndex] = segment.points.size
                run++
                val start = segment.points.take(3)
                if (start.size == 3 && start.zipWithNext().all { (a, b) -> b.pointIndex == a.pointIndex + 1 }) {
                    val firstTime = start[0].recordedAt
                    val lastTime = start[2].recordedAt
                    val middleTime = start[1].recordedAt
                    if (firstTime != null && middleTime != null && lastTime != null &&
                        firstTime < middleTime && middleTime < lastTime &&
                        java.time.Duration.between(firstTime, lastTime) <= java.time.Duration.ofSeconds(15) &&
                        TrackAnalyzer.distanceM(start[0].coordinate, start[1].coordinate) >= 15.0 &&
                        TrackAnalyzer.distanceM(start[1].coordinate, start[2].coordinate) <= 5.0) suspectStarts++
                }
                val gps = segment.points.map { it.elevationM?.takeIf { height -> height.isFinite() && height in -12_000.0..10_000.0 } }
                val reference = segment.points.firstOrNull()?.pressureHpa
                val raw = if (usePressure) segment.points.map { pressureRelativeHeightM(reference!!, it.pressureHpa!!) } else gps
                fun endpointEstimate(index: Int, direction: Int): Double? {
                    val height = raw[index] ?: return null
                    val indices = (1..3).map { index + direction * it }
                    if (indices.any { it !in raw.indices || raw[it] == null }) return height
                    val ordered = listOf(index) + indices
                    if (ordered.zipWithNext().any { (a, b) ->
                            abs(segment.points[a].pointIndex - segment.points[b].pointIndex) != 1
                        }) return height
                    val neighbours = indices.map { raw[it]!! }.sorted()
                    val median = neighbours[1]
                    return if (neighbours.last() - neighbours.first() <= 5.0 && abs(height - median) >= 10.0)
                        listOf(height, raw[indices[0]]!!, raw[indices[1]]!!).sorted()[1] else height
                }
                segment.points.forEachIndexed { i, point ->
                    val connected = i > 0 && point.pointIndex == segment.points[i - 1].pointIndex + 1
                    if (connected) distance += TrackAnalyzer.distanceM(segment.points[i - 1].coordinate, point.coordinate)
                    else run++
                    val height = raw[i]
                    if (height == null) run++
                    val hasNext = i < raw.lastIndex && segment.points[i + 1].pointIndex == point.pointIndex + 1
                    val smooth = if (height != null && connected && hasNext &&
                        segment.points[i + 1].pointIndex == point.pointIndex + 1 && raw[i - 1] != null && raw[i + 1] != null)
                        listOf(raw[i - 1]!!, height, raw[i + 1]!!).sorted()[1]
                    else if (height != null && (!connected || raw.getOrNull(i - 1) == null)) endpointEstimate(i, 1)
                    else if (height != null && (!hasNext || raw.getOrNull(i + 1) == null)) endpointEstimate(i, -1)
                    else height
                    samples += ElevationSample(segmentIndex, i, distance, point.coordinate, gps[i], smooth, run, connected, height)
                }
            }
            val edges = ArrayList<Edge>()
            for (i in 1 until samples.size) {
                val a = samples[i - 1]; val b = samples[i]
                if (b.connectedToPrevious && a.segmentOrdinal == b.segmentOrdinal && b.distanceM > a.distanceM) {
                    val rise = if (a.elevationRun == b.elevationRun && a.calculationElevationM != null && b.calculationElevationM != null)
                        b.calculationElevationM - a.calculationElevationM else null
                    edges += Edge(i - 1, i, a.distanceM, b.distanceM, rise)
                }
            }
            return RouteElevationAnalysis(samples.toList(), offsets, sizes, edges, suspectStarts, usePressure)
        }
    }
}
