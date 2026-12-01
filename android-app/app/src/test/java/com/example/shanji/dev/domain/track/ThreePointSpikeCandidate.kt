package com.example.shanji.dev.domain.track

/** Offline experiment only. Findings reference raw points; they do not delete or replace them. */
internal object ThreePointSpikeCandidate {
    enum class Finding { UNASSESSED, NO_ISOLATED_SPIKE_EVIDENCE, SUSPECT_ISOLATED_SPIKE }
    data class Assessment(val index: Int, val finding: Finding, val reason: String, val lookaheadNanos: Long? = null)
    // Deliberately experimental constants, not a profile installed in RecordingLocationService.
    private const val MAX_LEG_NANOS = 10_000_000_000L
    private const val SPEED_CANDIDATE_MPS = 8.0

    fun assess(samples: List<RecordedSample>): List<Assessment> = samples.indices.map { i ->
        if (i == 0 || i == samples.lastIndex) return@map Assessment(i, Finding.UNASSESSED, "endpoint")
        val a = samples[i-1]
        val b = samples[i]
        val c = samples[i+1]
        if (a.sessionId != b.sessionId || b.sessionId != c.sessionId ||
            a.segmentIndex != b.segmentIndex || b.segmentIndex != c.segmentIndex) {
            return@map Assessment(i, Finding.UNASSESSED, "boundary")
        }
        if (a.sequence >= b.sequence || b.sequence >= c.sequence ||
            a.elapsedRealtimeNanos >= b.elapsedRealtimeNanos || b.elapsedRealtimeNanos >= c.elapsedRealtimeNanos) {
            return@map Assessment(i, Finding.UNASSESSED, "order")
        }
        val validator = RecordedSampleValidator()
        if (listOf(a,b,c).any { validator.decide(it,null,HikingRecordingQualityPolicy.create()).status != SampleDecisionStatus.ACCEPTED }) {
            return@map Assessment(i, Finding.UNASSESSED, "quality")
        }
        val ab = b.elapsedRealtimeNanos-a.elapsedRealtimeNanos
        val bc = c.elapsedRealtimeNanos-b.elapsedRealtimeNanos
        if (ab > MAX_LEG_NANOS || bc > MAX_LEG_NANOS) return@map Assessment(i, Finding.UNASSESSED, "gap")
        fun distance(x: RecordedSample, y: RecordedSample) = TrackAnalyzer.distanceM(
            Wgs84Coordinate(x.latitudeDeg,x.longitudeDeg), Wgs84Coordinate(y.latitudeDeg,y.longitudeDeg))
        // Accuracy radii are a heuristic allowance, not proven bounds on actual errors.
        fun excessSpeed(x: RecordedSample, y: RecordedSample, dt: Long) =
            (distance(x,y)-checkNotNull(x.horizontalAccuracyM)-checkNotNull(y.horizontalAccuracyM)).coerceAtLeast(0.0)/(dt/1e9)
        val outAndBack = excessSpeed(a,b,ab)>SPEED_CANDIDATE_MPS && excessSpeed(b,c,bc)>SPEED_CANDIDATE_MPS
        val continuousEndpoints = distance(a,c)/((ab+bc)/1e9)<=SPEED_CANDIDATE_MPS
        Assessment(i, if (outAndBack && continuousEndpoints) Finding.SUSPECT_ISOLATED_SPIKE
            else Finding.NO_ISOLATED_SPIKE_EVIDENCE, if (outAndBack && continuousEndpoints) "out_and_back" else "not_isolated",
            bc)
    }
}
