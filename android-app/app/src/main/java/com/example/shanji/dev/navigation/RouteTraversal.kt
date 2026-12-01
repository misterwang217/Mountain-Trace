package com.example.shanji.dev.navigation

import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import kotlin.math.*

/** Session-local geometric coverage, not a stored track or physical verification of walking. */
data class RouteTraversalSnapshot(
    val overlay: MapDisplayTrack? = null,
    val confirmedMeters: Double = 0.0,
    val limited: Boolean = false,
    val reason: String = "NO_CONFIRMED_INTERVAL",
)

private data class TraversalInterval(val from: Double, val to: Double)
private data class TraversalAnchor(val fix: NavigationFix, val segment: Int, val progress: Double)

/** Additional walking-display policies are uncalibrated. No navigation fix or source GPX is changed. */
class RouteTraversalTracker(
    private val index: RouteFollowingIndex,
    private val maximumDisplayPoints: Int = 2000,
    private val maximumIntervals: Int = 1000,
) {
    init { require(maximumDisplayPoints in 2..2000 && maximumIntervals in 1..1000) }
    private var epoch: Long? = null
    private var anchor: TraversalAnchor? = null
    private var latestObservedAt: Long? = null
    private var latestGeneration: Long? = null
    private val recentIds = linkedSetOf<String>()
    private var intervals = emptyMap<Int, List<TraversalInterval>>()
    private var snapshot = RouteTraversalSnapshot()

    fun reset() {
        epoch = null; anchor = null; latestObservedAt = null; latestGeneration = null
        recentIds.clear(); intervals = emptyMap(); snapshot = RouteTraversalSnapshot()
    }

    fun update(result: RouteFollowingResult, trackingEpoch: Long = 0L): RouteTraversalSnapshot {
        require(trackingEpoch >= 0L)
        if (epoch != trackingEpoch) { reset(); epoch = trackingEpoch }
        if (snapshot.limited) return snapshot
        val fix = result.fix
        if (index.unsupportedReason != null) return interrupted("UNSUPPORTED_ROUTE")
        if (fix != null) {
            if (latestGeneration?.let { fix.generation < it } == true) return interrupted("OLD_GENERATION")
            if (latestObservedAt?.let { fix.observedElapsedRealtimeNanos <= it } == true ||
                fix.observationId?.let { it in recentIds } == true) {
                if (result.status != RouteFollowingStatus.MATCHED || result.ambiguity) anchor = null
                return snapshot.copy(reason = "DUPLICATE_OBSERVATION").also { snapshot = it }
            }
            latestObservedAt = fix.observedElapsedRealtimeNanos
            latestGeneration = fix.generation
            fix.observationId?.let { id ->
                if (recentIds.size >= 256) recentIds.remove(recentIds.first())
                recentIds.add(id)
            }
        }
        if (result.status != RouteFollowingStatus.MATCHED || result.ambiguity || fix == null) return interrupted("ANCHOR_INTERRUPTED")
        val accuracy = fix.reportedAccuracyMeters?.toDouble()
        val crossTrack = result.crossTrackMeters
        if (accuracy == null || accuracy > 10.0 || crossTrack == null || !crossTrack.isFinite() || crossTrack < 0.0 ||
            crossTrack > max(5.0, accuracy) || fix.receivedElapsedRealtimeNanos - fix.observedElapsedRealtimeNanos > 10_000_000_000L) {
            return interrupted("QUALITY_INSUFFICIENT")
        }
        val progress = result.progressMeters
        val segment = index.segments.firstOrNull { it.ordinal == result.matchedSegmentIndex }
        val edge = segment?.edges?.firstOrNull { it.edgeIndex == result.matchedEdgeIndex }
        if (progress == null || !progress.isFinite() || segment == null || edge == null ||
            progress < -1e-6 || progress > segment.lengthMeters + 1e-6 ||
            progress < edge.startMeters - 1e-6 || progress > edge.startMeters + edge.lengthMeters + 1e-6) return interrupted("INVALID_MATCH")
        val boundedProgress = progress.coerceIn(0.0, segment.lengthMeters)
        val current = TraversalAnchor(fix, segment.ordinal, boundedProgress)
        val previous = anchor
        anchor = current
        if (previous == null || previous.segment != current.segment) return snapshot.copy(reason = "WAITING_FOR_CONTINUOUS_PAIR").also { snapshot = it }
        val elapsed = fix.observedElapsedRealtimeNanos - previous.fix.observedElapsedRealtimeNanos
        val delta = abs(boundedProgress - previous.progress)
        // Accuracy allowance is capped at 2m: wide reports cannot justify large jumps.
        val allowance = min(35.0, 3.0 * elapsed / 1_000_000_000.0 +
            min(2.0, accuracy + (previous.fix.reportedAccuracyMeters?.toDouble() ?: 0.0)))
        if (elapsed <= 0L || elapsed > 10_000_000_000L || delta > allowance) return snapshot.copy(reason = "GAP_OR_JUMP_REJECTED").also { snapshot = it }
        if (delta <= 1e-6) return snapshot.copy(reason = "NO_NEW_INTERVAL").also { snapshot = it }
        val next = intervals.toMutableMap()
        val added = TraversalInterval(min(boundedProgress, previous.progress), max(boundedProgress, previous.progress))
        next[segment.ordinal] = union(next[segment.ordinal].orEmpty() + added)
        if (next.values.sumOf { it.size } > maximumIntervals) return limitReached()
        val overlay = buildOverlay(next) ?: return limitReached()
        intervals = next.toMap()
        snapshot = RouteTraversalSnapshot(overlay, intervals.values.sumOf { list -> list.sumOf { it.to - it.from } },
            reason = "CONFIRMED_INTERVAL")
        return snapshot
    }

    private fun interrupted(reason: String): RouteTraversalSnapshot {
        anchor = null
        return snapshot.copy(reason = reason).also { snapshot = it }
    }

    private fun limitReached(): RouteTraversalSnapshot {
        anchor = null
        return snapshot.copy(limited = true, reason = "LIMITED_DISPLAY_BUDGET").also { snapshot = it }
    }

    private fun union(source: List<TraversalInterval>): List<TraversalInterval> {
        val output = mutableListOf<TraversalInterval>()
        for (range in source.sortedBy { it.from }) {
            val previous = output.lastOrNull()
            if (previous != null && range.from <= previous.to) output[output.lastIndex] = TraversalInterval(previous.from, max(previous.to, range.to))
            else output.add(range)
        }
        return output
    }

    private fun buildOverlay(source: Map<Int, List<TraversalInterval>>): MapDisplayTrack? {
        val output = mutableListOf<List<Wgs84Coordinate>>()
        var pointCount = 0
        for (segment in index.segments) for (range in source[segment.ordinal].orEmpty()) {
            val points = mutableListOf<Wgs84Coordinate>()
            for (edge in segment.edges) {
                val from = max(range.from, edge.startMeters)
                val to = min(range.to, edge.startMeters + edge.lengthMeters)
                if (to <= from) continue
                if (points.isEmpty()) {
                    points.add(coordinate(segment, edge, from))
                    pointCount++
                }
                points.add(coordinate(segment, edge, to)); pointCount++
                if (pointCount > maximumDisplayPoints) return null
            }
            if (points.size >= 2) output.add(points.toList())
        }
        return MapDisplayTrack(output.toList(), pointCount, pointCount,
            discontinuityCount = (output.size - 1).coerceAtLeast(0))
    }

    private fun coordinate(segment: RouteSegmentGeometry, edge: RouteEdge, progress: Double): Wgs84Coordinate {
        val t = ((progress - edge.startMeters) / edge.lengthMeters).coerceIn(0.0, 1.0)
        val x = edge.ax + t * (edge.bx - edge.ax)
        val y = edge.ay + t * (edge.by - edge.ay)
        val radius = 6_371_008.8
        return Wgs84Coordinate(segment.origin.latitudeDeg + Math.toDegrees(y / radius),
            segment.origin.longitudeDeg + Math.toDegrees(x / (radius * cos(Math.toRadians(segment.origin.latitudeDeg)))))
    }
}
