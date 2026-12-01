package com.example.shanji.dev.ui.map

import com.example.shanji.dev.domain.track.TrackAnalyzer

/** Request-local display candidates, never an accepted recording anchor or stored sensor point. */
internal class MapFixConfirmation {
    private var candidate: Pair<MapLocationFix, Long>? = null
    // Keep chronology even when a newer poor observation clears the candidate.
    private var latestObservedAt = -1L

    fun reset() { candidate = null; latestObservedAt = -1L }

    fun observe(fix: MapLocationFix, observedAt: Long, now: Long): Boolean {
        if (observedAt < 0 || now < observedAt || now - observedAt > MAP_LOCATION_MAX_AGE_NANOS) return false
        if (observedAt <= latestObservedAt) return false
        latestObservedAt = observedAt
        if (fix.accuracyM > 20f) { candidate = null; return false }
        val previous = candidate
        if (previous != null) {
            val elapsed = observedAt - previous.second
            if (now - previous.second <= MAP_LOCATION_MAX_AGE_NANOS && elapsed >= 1_000_000_000L) {
                val allowance = previous.first.accuracyM + fix.accuracyM + 8.0 * elapsed / 1_000_000_000.0
                if (TrackAnalyzer.distanceM(previous.first.coordinate, fix.coordinate) <= allowance) {
                    candidate = null
                    return true
                }
            } else if (elapsed < 1_000_000_000L) return false
        }
        // Re-anchor to the new candidate after disagreement/expiration; never lock onto the outlier.
        candidate = fix to observedAt
        return false
    }
}
