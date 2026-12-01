package com.example.shanji.dev.ui

import java.util.Locale

/** Readable display bounds only; never changes the source curve or derived statistics. */
internal fun elevationVerticalScale(heights: List<Double>): Pair<Double, Double> {
    val valid = heights.filter { it.isFinite() }
    val minimum = valid.minOrNull() ?: 0.0
    val maximum = valid.maxOrNull() ?: minimum
    val middle = (minimum + maximum) / 2.0
    val span = maxOf(20.0, (maximum - minimum) * 1.16)
    return middle - span / 2.0 to middle + span / 2.0
}

internal fun elevationDistanceValue(distanceM: Double, endM: Double): String =
    if (endM < 1000.0) String.format(Locale.ROOT, "%.0f", distanceM)
    else String.format(Locale.ROOT, "%.2f", distanceM / 1000.0)

internal fun elevationDistanceLabel(distanceM: Double, endM: Double): String =
    elevationDistanceValue(distanceM, endM) + if (endM < 1000.0) " m" else " km"


internal data class ElevationDisplayPoint(val distanceM: Double, val heightM: Double)
internal data class ElevationDisplayCubic(
    val from: ElevationDisplayPoint, val control1: ElevationDisplayPoint,
    val control2: ElevationDisplayPoint, val to: ElevationDisplayPoint,
)

/** Display only: distance-uniform averaging, independent of the original sampling density.
 * The smoothing footprint follows the visible window, so overview suppresses fine detail
 * while zooming reveals it. Source segments/missing runs must be supplied separately.
 */
internal fun elevationTrendPaths(source: List<ElevationDisplayPoint>, windowLengthM: Double): List<List<ElevationDisplayPoint>> {
    val runs = mutableListOf<MutableList<ElevationDisplayPoint>>()
    var run = mutableListOf<ElevationDisplayPoint>()
    source.forEach { point ->
        if (!point.distanceM.isFinite() || !point.heightM.isFinite()) {
            if (run.isNotEmpty()) runs += run
            run = mutableListOf()
        } else {
            if (run.isNotEmpty() && point.distanceM <= run.last().distanceM) {
                runs += run; run = mutableListOf()
            }
            run += point
        }
    }
    if (run.isNotEmpty()) runs += run
    return runs.map { points ->
        if (points.size < 3) return@map points.toList()
        val start = points.first().distanceM
        val span = points.last().distanceM - start
        val count = kotlin.math.ceil(span / maxOf(windowLengthM, span) * 96).toInt().coerceIn(2, 96)
        var index = 0
        var values = List(count) { i ->
            val distance = start + span * i / (count - 1)
            while (index < points.lastIndex - 1 && points[index + 1].distanceM < distance) index++
            val a = points[index]; val b = points[index + 1]
            val t = ((distance - a.distanceM) / (b.distanceM - a.distanceM)).coerceIn(0.0, 1.0)
            ElevationDisplayPoint(distance, a.heightM + (b.heightM - a.heightM) * t)
        }
        repeat(2) {
            val previous = values
            values = previous.mapIndexed { i, point ->
                // Retain segment endpoints; average only inside this uninterrupted run.
                if (i == 0 || i == previous.lastIndex) point else {
                    var sum = 0.0; var weight = 0.0
                    for (j in maxOf(0, i - 2)..minOf(previous.lastIndex, i + 2)) {
                        val w = 3.0 - kotlin.math.abs(j - i)
                        sum += previous[j].heightM * w; weight += w
                    }
                    point.copy(heightM = sum / weight)
                }
            }
        }
        values
    }
}

/** Monotone cubic controls round corners without overshooting either endpoint height. */
internal fun elevationDisplayCubics(points: List<ElevationDisplayPoint>): List<ElevationDisplayCubic> {
    if (points.size < 2) return emptyList()
    val slopes = points.zipWithNext().map { (a, b) -> (b.heightM - a.heightM) / (b.distanceM - a.distanceM) }
    val tangent = points.indices.map { i ->
        when (i) {
            0 -> slopes.first()
            points.lastIndex -> slopes.last()
            else -> {
                val before = slopes[i - 1]; val after = slopes[i]
                if (before * after <= 0.0) 0.0
                else 2.0 * before * after / (before + after)
            }
        }
    }
    return points.zipWithNext().mapIndexed { i, (a, b) ->
        val third = (b.distanceM - a.distanceM) / 3.0
        val low = minOf(a.heightM, b.heightM); val high = maxOf(a.heightM, b.heightM)
        ElevationDisplayCubic(a,
            ElevationDisplayPoint(a.distanceM + third, (a.heightM + tangent[i] * third).coerceIn(low, high)),
            ElevationDisplayPoint(b.distanceM - third, (b.heightM - tangent[i + 1] * third).coerceIn(low, high)), b)
    }
}
