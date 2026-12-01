package com.example.shanji.dev.navigation

import com.example.shanji.dev.domain.track.Track
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import kotlin.math.*

/** Policy thresholds are conservative software choices, not physical calibration. */
data class RouteFollowingPolicy(
    val maximumReportedAccuracyMeters: Double = 25.0,
    val ambiguityFloorMeters: Double = 5.0,
    val offRouteFloorMeters: Double = 25.0,
    val offRouteUncertaintyFactor: Double = 3.0,
    val returnFloorMeters: Double = 12.0,
    val returnUncertaintyFactor: Double = 1.5,
    val offRouteObservationCount: Int = 3,
    val offRouteSpanNanos: Long = 5_000_000_000L,
    val returnObservationCount: Int = 2,
    val maximumGapNanos: Long = 10_000_000_000L,
) {
    init {
        require(listOf(maximumReportedAccuracyMeters, ambiguityFloorMeters, offRouteFloorMeters,
            offRouteUncertaintyFactor, returnFloorMeters, returnUncertaintyFactor).all { it.isFinite() && it > 0.0 && it <= 1000.0 })
        require(returnFloorMeters < offRouteFloorMeters && returnUncertaintyFactor < offRouteUncertaintyFactor)
        require(offRouteObservationCount in 3..100 && returnObservationCount in 2..100)
        require(offRouteSpanNanos in 5_000_000_000L..60_000_000_000L)
        require(maximumGapNanos in 1L..10_000_000_000L)
    }
}

enum class RouteDirection { UNKNOWN, FORWARD, REVERSE }
enum class RouteFollowingStatus { WAITING, MATCHED, AMBIGUOUS, QUALITY_INSUFFICIENT, OFF_ROUTE, STALE, UNAVAILABLE }

data class RouteFollowingResult(
    val fix: NavigationFix?,
    val status: RouteFollowingStatus,
    val progressMeters: Double? = null,
    val remainingMeters: Double? = null,
    val crossTrackMeters: Double? = null,
    val direction: RouteDirection = RouteDirection.UNKNOWN,
    val ambiguity: Boolean = false,
    val reason: String,
    val matchedSegmentIndex: Int? = null,
    val matchedEdgeIndex: Int? = null,
    val deviationThresholdMeters: Double? = null,
    val outsideObservationCount: Int = 0,
)

private const val EARTH_RADIUS_METERS = 6_371_008.8
private data class XY(val x: Double, val y: Double)
private fun project(coordinate: Wgs84Coordinate, origin: Wgs84Coordinate): XY = XY(
    EARTH_RADIUS_METERS * Math.toRadians(coordinate.longitudeDeg - origin.longitudeDeg) * cos(Math.toRadians(origin.latitudeDeg)),
    EARTH_RADIUS_METERS * Math.toRadians(coordinate.latitudeDeg - origin.latitudeDeg))
internal data class RouteEdge(val edgeIndex: Int, val ax: Double, val ay: Double,
    val bx: Double, val by: Double, val startMeters: Double, val lengthMeters: Double)
internal data class RouteSegmentGeometry(val ordinal: Int, val origin: Wgs84Coordinate,
    val edges: List<RouteEdge>, val lengthMeters: Double)

/** Full original GPX points only. Segments are independent, with no connecting synthetic edge. */
class RouteFollowingIndex private constructor(
    internal val segments: List<RouteSegmentGeometry>,
    val unsupportedReason: String?,
) {
    companion object {
        const val MAX_POINTS = 100_000
        fun fromTrack(track: Track): RouteFollowingIndex {
            var pointCount = 0L
            for (segment in track.segments) {
                pointCount += segment.points.size.toLong()
                if (pointCount > MAX_POINTS || track.segments.size > MAX_POINTS) return RouteFollowingIndex(emptyList(), "ROUTE_TOO_LARGE")
            }
            val geometries = mutableListOf<RouteSegmentGeometry>()
            for ((ordinal, segment) in track.segments.withIndex()) {
                val points = segment.points
                if (points.isEmpty()) continue
                val origin = points.first().coordinate
                val edges = mutableListOf<RouteEdge>()
                var length = 0.0
                var previous: XY? = null
                var previousPointIndex: Int? = null
                for ((i, point) in points.withIndex()) {
                    if (point.trackIndex != segment.trackIndex || point.segmentIndex != segment.segmentIndex ||
                        previousPointIndex?.let { point.pointIndex != it + 1 } == true) {
                        return RouteFollowingIndex(emptyList(), "ROUTE_POINT_IDENTITY_GAP")
                    }
                    val coordinate = point.coordinate
                    if (abs(coordinate.latitudeDeg) >= 85.0 || abs(coordinate.longitudeDeg - origin.longitudeDeg) > 180.0) {
                        return RouteFollowingIndex(emptyList(), "UNSUPPORTED_ROUTE_GEOMETRY")
                    }
                    val xy = project(coordinate, origin)
                    if (hypot(xy.x, xy.y) > 100_000.0) return RouteFollowingIndex(emptyList(), "UNSUPPORTED_ROUTE_GEOMETRY")
                    previous?.let { a ->
                        val edgeLength = hypot(xy.x - a.x, xy.y - a.y)
                        if (edgeLength > 20_000.0) return RouteFollowingIndex(emptyList(), "UNSUPPORTED_ROUTE_GEOMETRY")
                        if (edgeLength > 1e-6) {
                            edges.add(RouteEdge(i - 1, a.x, a.y, xy.x, xy.y, length, edgeLength))
                            length += edgeLength
                        }
                    }
                    previous = xy
                    previousPointIndex = point.pointIndex
                }
                if (edges.isNotEmpty()) geometries.add(RouteSegmentGeometry(ordinal, origin, edges.toList(), length))
            }
            return RouteFollowingIndex(geometries.toList(), if (geometries.isEmpty()) "NO_ROUTE_EDGES" else null)
        }
    }
}

private data class Match(val segment: RouteSegmentGeometry, val edge: RouteEdge,
    val progress: Double, val distance: Double)

/** Local planar route evidence, never coordinate snapping, turn instructions or a truth estimator. */
class RouteFollowingEngine(
    private val index: RouteFollowingIndex,
    private val policy: RouteFollowingPolicy = RouteFollowingPolicy(),
    private val preferredDirection: RouteDirection = RouteDirection.UNKNOWN,
) {
    private var epoch: Long? = null
    private var latestGeneration: Long? = null
    private var latestObservedAt: Long? = null
    private val observationIds = linkedSetOf<String>()
    private var offRoute = false
    private var outsideCount = 0
    private var outsideSince: Long? = null
    private var returnCount = 0
    private var direction = RouteDirection.UNKNOWN
    private var anchor: Match? = null
    private var anchorAt: Long? = null
    private var anchorUncertainty = 0.0
    private var previousMatch: Match? = null
    private var previousUncertainty = 0.0

    fun reset() {
        epoch = null; latestGeneration = null; latestObservedAt = null; observationIds.clear()
        clearEvidence()
    }

    private fun clearEvidence() {
        offRoute = false; outsideCount = 0; outsideSince = null; returnCount = 0
        direction = RouteDirection.UNKNOWN; anchor = null; anchorAt = null; previousMatch = null
    }

    fun update(snapshot: NavigationSnapshot, trackingEpoch: Long = 0L): RouteFollowingResult {
        require(trackingEpoch >= 0L)
        val fix = snapshot.fix
        fun result(status: RouteFollowingStatus, reason: String, ambiguous: Boolean = false) =
            RouteFollowingResult(fix, status, ambiguity = ambiguous, reason = reason)
        if (epoch != trackingEpoch) { reset(); epoch = trackingEpoch }
        if (snapshot.status != NavigationStatus.UNCERTAIN || fix == null) {
            clearEvidence(); latestObservedAt = null; observationIds.clear()
            return result(when (snapshot.status) {
                NavigationStatus.WAITING -> RouteFollowingStatus.WAITING
                NavigationStatus.STALE -> RouteFollowingStatus.STALE
                else -> RouteFollowingStatus.UNAVAILABLE
            }, snapshot.reason)
        }
        if (latestGeneration?.let { fix.generation < it } == true) {
            clearEvidence()
            return result(RouteFollowingStatus.QUALITY_INSUFFICIENT, "OLD_GENERATION")
        }
        val previousAt = latestObservedAt
        if (previousAt?.let { fix.observedElapsedRealtimeNanos <= it } == true ||
            fix.observationId?.let { it in observationIds } == true) {
            return result(RouteFollowingStatus.QUALITY_INSUFFICIENT, "DUPLICATE_OR_OLD_OBSERVATION")
        }
        val gap = previousAt?.let { fix.observedElapsedRealtimeNanos - it }
        if (gap != null && gap > policy.maximumGapNanos) clearEvidence()
        latestGeneration = fix.generation
        latestObservedAt = fix.observedElapsedRealtimeNanos
        fix.observationId?.let { id ->
            // Bounded recent-ID deduplication; strictly increasing original timestamps remain mandatory.
            if (observationIds.size >= 256) observationIds.remove(observationIds.first())
            observationIds.add(id)
        }
        if (fix.receivedElapsedRealtimeNanos - fix.observedElapsedRealtimeNanos > policy.maximumGapNanos) {
            clearEvidence()
            return result(RouteFollowingStatus.STALE, "OBSERVATION_EXPIRED")
        }
        val uncertainty = fix.reportedAccuracyMeters?.toDouble()
        if (uncertainty == null || uncertainty > policy.maximumReportedAccuracyMeters) {
            clearEvidence()
            return result(RouteFollowingStatus.QUALITY_INSUFFICIENT, "UNCALIBRATED_ACCURACY_INSUFFICIENT")
        }
        index.unsupportedReason?.let {
            clearEvidence()
            return result(RouteFollowingStatus.UNAVAILABLE, it)
        }
        val candidates = mutableListOf<Match>()
        for (segment in index.segments) {
            val coordinate = fix.coordinateWgs84
            if (abs(coordinate.latitudeDeg) >= 85.0 || abs(coordinate.longitudeDeg - segment.origin.longitudeDeg) > 180.0) {
                clearEvidence()
                return result(RouteFollowingStatus.UNAVAILABLE, "UNSUPPORTED_FIX_GEOMETRY")
            }
            val p = project(coordinate, segment.origin)
            if (hypot(p.x, p.y) > 120_000.0) continue
            for (edge in segment.edges) {
                val dx = edge.bx - edge.ax; val dy = edge.by - edge.ay
                val t = (((p.x - edge.ax) * dx + (p.y - edge.ay) * dy) / (edge.lengthMeters * edge.lengthMeters)).coerceIn(0.0, 1.0)
                candidates.add(Match(segment, edge, edge.startMeters + t * edge.lengthMeters,
                    hypot(p.x - edge.ax - t * dx, p.y - edge.ay - t * dy)))
            }
        }
        val best = candidates.minByOrNull { it.distance } ?: run {
            clearEvidence(); return result(RouteFollowingStatus.UNAVAILABLE, "OUTSIDE_LOCAL_MODEL")
        }
        val band = max(policy.ambiguityFloorMeters, uncertainty)
        val alternatives = candidates.filter { it.distance <= best.distance + band }
        // Adjacent edges meeting at one vertex share a route station, not two route choices.
        val ambiguous = alternatives.any {
            val progressDifference = abs(it.progress - best.progress)
            val tangentDot = ((it.edge.bx - it.edge.ax) * (best.edge.bx - best.edge.ax) +
                (it.edge.by - it.edge.ay) * (best.edge.by - best.edge.ay)) /
                (it.edge.lengthMeters * best.edge.lengthMeters)
            it.segment.ordinal != best.segment.ordinal ||
                progressDifference > max(2.0 * band, 10.0) ||
                progressDifference > 1.0 && (tangentDot < -0.5 ||
                    abs(it.edge.edgeIndex - best.edge.edgeIndex) > 1 && tangentDot < 0.5)
        }
        // Departure concerns distance to the whole route, not which edge supplies progress.
        // Far-away projections on one subdivided straight line can themselves be ambiguous.
        val enter = max(policy.offRouteFloorMeters, uncertainty * policy.offRouteUncertaintyFactor)
        val exit = max(policy.returnFloorMeters, uncertainty * policy.returnUncertaintyFactor)
        if (!offRoute) {
            if (best.distance > enter) {
                if (outsideSince == null) outsideSince = fix.observedElapsedRealtimeNanos
                outsideCount++
                if (outsideCount >= policy.offRouteObservationCount &&
                    fix.observedElapsedRealtimeNanos - outsideSince!! >= policy.offRouteSpanNanos) offRoute = true
            } else { outsideCount = 0; outsideSince = null }
        } else if (best.distance < exit && !ambiguous) {
            returnCount++
            if (returnCount >= policy.returnObservationCount) { offRoute = false; returnCount = 0; outsideCount = 0; outsideSince = null }
        } else returnCount = 0
        if (offRoute || best.distance > enter) {
            // Never turn departure evidence into a selected edge, movement or traversal anchor.
            direction = RouteDirection.UNKNOWN; anchor = null; anchorAt = null; previousMatch = null
            return RouteFollowingResult(fix,
                if (offRoute) RouteFollowingStatus.OFF_ROUTE else RouteFollowingStatus.QUALITY_INSUFFICIENT,
                crossTrackMeters = best.distance, ambiguity = ambiguous,
                reason = if (offRoute) "PERSISTENT_OFF_ROUTE_POLICY" else "OFF_ROUTE_PENDING",
                deviationThresholdMeters = enter, outsideObservationCount = outsideCount)
        }
        if (ambiguous) {
            clearEvidence()
            return result(RouteFollowingStatus.AMBIGUOUS, "MULTIPLE_ROUTE_CANDIDATES", true)
        }
        if (previousMatch?.segment?.ordinal?.let { it != best.segment.ordinal } == true) clearEvidence()
        // A single large along-route jump cannot establish movement direction.
        val prior = previousMatch
        if (prior != null && gap != null && abs(best.progress - prior.progress) >
            12.0 * gap / 1_000_000_000.0 + previousUncertainty + uncertainty) {
            direction = RouteDirection.UNKNOWN; anchor = null; anchorAt = null
        }
        if (best.distance <= enter && !offRoute) {
            val directionAnchor = anchor
            val timeAnchor = anchorAt
            if (directionAnchor == null || timeAnchor == null) {
                anchor = best; anchorAt = fix.observedElapsedRealtimeNanos; anchorUncertainty = uncertainty
            } else if (fix.observedElapsedRealtimeNanos - timeAnchor >= 5_000_000_000L) {
                val delta = best.progress - directionAnchor.progress
                if (abs(delta) > max(10.0, anchorUncertainty + uncertainty)) {
                    direction = if (delta > 0.0) RouteDirection.FORWARD else RouteDirection.REVERSE
                    anchor = best; anchorAt = fix.observedElapsedRealtimeNanos; anchorUncertainty = uncertainty
                }
            }
        } else { direction = RouteDirection.UNKNOWN; anchor = null; anchorAt = null }
        previousMatch = best; previousUncertainty = uncertainty
        val plannedDirection = if (preferredDirection != RouteDirection.UNKNOWN) preferredDirection else direction
        val remaining = when (plannedDirection) {
            RouteDirection.FORWARD -> best.segment.lengthMeters - best.progress
            RouteDirection.REVERSE -> best.progress
            RouteDirection.UNKNOWN -> null
        }
        return RouteFollowingResult(fix,
            RouteFollowingStatus.MATCHED,
            progressMeters = best.progress, remainingMeters = remaining, crossTrackMeters = best.distance,
            direction = direction, reason = if (gap != null && gap > policy.maximumGapNanos) "MATCH_AFTER_GAP" else "GEOMETRIC_MATCH_UNCALIBRATED",
            matchedSegmentIndex = best.segment.ordinal, matchedEdgeIndex = best.edge.edgeIndex,
            deviationThresholdMeters = enter, outsideObservationCount = outsideCount)
    }
}
