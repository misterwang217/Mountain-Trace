package com.example.shanji.dev.ui.map

import androidx.compose.ui.geometry.Offset
import com.example.shanji.dev.domain.track.*
import kotlin.math.*

/** Display-coordinate index; selection always resolves back to an original source edge. */
internal class AMapElevationGeometry(val analysis: RouteElevationAnalysis,
    convert: (Wgs84Coordinate) -> AMapDisplayCoordinate) {
    private val converted = analysis.samples.map { convert(it.coordinate) }
    private val origin = converted.firstOrNull()?.longitude ?: 0.0
    private fun world(p: AMapDisplayCoordinate): Pair<Double, Double> =
        (((p.longitude - origin + 540) % 360) - 180) / 360 to
            ln(tan(PI / 4 + Math.toRadians(p.latitude.coerceIn(-85.0, 85.0)) / 2)) / (2 * PI)
    private val worlds = converted.map(::world)
    private val minX = worlds.minOfOrNull { it.first } ?: 0.0
    private val minY = worlds.minOfOrNull { it.second } ?: 0.0
    private val span = maxOf((worlds.maxOfOrNull { it.first } ?: minX) - minX,
        (worlds.maxOfOrNull { it.second } ?: minY) - minY, 1e-10)
    private fun normalized(p: Pair<Double, Double>) = Offset(((p.first - minX) / span).toFloat(), ((p.second - minY) / span).toFloat())
    private val points = worlds.map(::normalized)
    private val offsets = analysis.samples.withIndex().groupBy { it.value.segmentOrdinal }.mapValues { it.value.first().index }
    private val grid = HashMap<Int, MutableList<Int>>()
    init {
        analysis.edges.forEachIndexed { index, edge ->
            val a = points[edge.from]; val b = points[edge.to]
            val steps = maxOf(1, ceil(maxOf(abs(a.x - b.x), abs(a.y - b.y)) * 64).toInt())
            var previous = -1
            for (i in 0..steps) {
                val p = a + (b - a) * (i.toFloat() / steps)
                val key = (p.y * 64).toInt().coerceIn(0, 63) * 64 + (p.x * 64).toInt().coerceIn(0, 63)
                if (key != previous) grid.getOrPut(key) { ArrayList() }.add(index)
                previous = key
            }
        }
    }
    fun coordinate(sample: ElevationSample): AMapDisplayCoordinate = converted[offsets.getValue(sample.segmentOrdinal) + sample.pointIndex]
    fun coordinate(position: ElevationPosition): AMapDisplayCoordinate {
        val index = offsets.getValue(position.segmentOrdinal) + position.startPointIndex
        val a = worlds[index]
        val b = worlds.getOrNull(index + 1)?.takeIf {
            analysis.samples[index + 1].segmentOrdinal == position.segmentOrdinal && analysis.samples[index + 1].connectedToPrevious
        } ?: a
        val x = a.first + (b.first - a.first) * position.fraction
        val y = a.second + (b.second - a.second) * position.fraction
        val lon = ((origin + x * 360 + 540) % 360) - 180
        return AMapDisplayCoordinate(Math.toDegrees(2 * atan(exp(y * 2 * PI)) - PI / 2), lon)
    }
    fun hit(target: AMapDisplayCoordinate, tolerancePoint: AMapDisplayCoordinate): ElevationPosition? {
        val p = normalized(world(target))
        val radius = (normalized(world(tolerancePoint)) - p).getDistance()
        if (!radius.isFinite() || radius <= 0) return null
        val x0 = floor((p.x - radius) * 64).toInt().coerceAtLeast(0)
        val x1 = ceil((p.x + radius) * 64).toInt().coerceAtMost(63)
        val y0 = floor((p.y - radius) * 64).toInt().coerceAtLeast(0)
        val y1 = ceil((p.y + radius) * 64).toInt().coerceAtMost(63)
        if (x0 > x1 || y0 > y1) return null
        val candidates = sortedSetOf<Int>()
        for (x in x0..x1) for (y in y0..y1) grid[y * 64 + x]?.let { candidates.addAll(it) }
        var best = radius
        var selected: ElevationPosition? = null
        for (index in candidates) {
            val edge = analysis.edges[index]
            val a = points[edge.from]; val delta = points[edge.to] - a
            val squared = delta.x * delta.x + delta.y * delta.y
            val t = if (squared == 0f) 0f else (((p.x - a.x) * delta.x + (p.y - a.y) * delta.y) / squared).coerceIn(0f, 1f)
            val distance = (p - a - delta * t).getDistance()
            if (distance < best) {
                best = distance
                val sample = analysis.samples[edge.from]
                selected = analysis.positionOnSegment(sample.segmentOrdinal, sample.pointIndex, t.toDouble())
            }
        }
        return selected
    }
}

/** SDK zoom is logarithmic. Finger expansion must reduce zoom, independent of chart range. */
internal fun elevationReverseZoomDelta(scaleFactor: Float): Float =
    if (scaleFactor.isFinite() && scaleFactor > 0f) (-ln(scaleFactor.toDouble()) / ln(2.0)).toFloat() else 0f
