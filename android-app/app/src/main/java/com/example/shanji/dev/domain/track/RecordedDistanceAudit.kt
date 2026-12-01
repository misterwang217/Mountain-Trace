package com.example.shanji.dev.domain.track

/** Composition of original adjacent-point distances, never a replacement activity metric. */
data class RecordedDistancePart(val connectionCount: Int, val distanceM: Double)

data class RecordedDistanceAudit(
    val continuous: RecordedDistancePart,
    val samplingGap: RecordedDistancePart,
    val unconfirmedEndpoint: RecordedDistancePart,
) {
    val totalConnectionCount: Int get() = continuous.connectionCount + samplingGap.connectionCount + unconfirmedEndpoint.connectionCount
    val totalDistanceM: Double get() = continuous.distanceM + samplingGap.distanceM + unconfirmedEndpoint.distanceM
    val uncertainConnectionCount: Int get() = samplingGap.connectionCount + unconfirmedEndpoint.connectionCount
    val uncertainDistanceM: Double get() = samplingGap.distanceM + unconfirmedEndpoint.distanceM
}

/** Runs before display thinning. A gap takes precedence, so overlapping causes never double count. */
internal fun auditRecordedDistance(
    track: Track,
    samples: List<RecordedSample>,
    confirmedSequences: Set<Long>,
): RecordedDistanceAudit {
    val counts = IntArray(3)
    val distances = DoubleArray(3)
    for (segment in track.segments) {
        for (index in 1 until segment.points.size) {
            val a = segment.points[index - 1]
            val b = segment.points[index]
            val from = samples[a.sourceOrder]
            val to = samples[b.sourceOrder]
            val category = when {
                to.elapsedRealtimeNanos - from.elapsedRealtimeNanos >
                    MapDisplayTrackBuilder.MAX_CONTINUOUS_INTERVAL_SECONDS * 1_000_000_000L -> 1
                from.sequence !in confirmedSequences || to.sequence !in confirmedSequences -> 2
                else -> 0
            }
            counts[category]++
            distances[category] += TrackAnalyzer.distanceM(a.coordinate, b.coordinate)
        }
    }
    fun part(index: Int) = RecordedDistancePart(counts[index], distances[index])
    return RecordedDistanceAudit(part(0), part(1), part(2))
}
