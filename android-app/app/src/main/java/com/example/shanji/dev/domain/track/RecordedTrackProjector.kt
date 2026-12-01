package com.example.shanji.dev.domain.track

import java.time.Instant

/** Read-only calculated view of already accepted recording samples. */
data class RecordedTrackProjection(
    val outline: TrackOutline,
    val distance: Metric,
    val totalTime: Metric,
    val minimumAltitude: Metric,
    val maximumAltitude: Metric,
    val elevationGain: Metric,
    val displayTrack: MapDisplayTrack? = null,
    val fieldTrialSelection: FieldTrialSelection? = null,
    /** Full-resolution confirmed reference, preserving breaks; never derived from sampled map points. */
    val followingTrack: Track? = null,
) {
    val sourcePointCount: Int get() = outline.sourcePointCount
    val displayPointCount: Int get() = outline.displayPointCount
    val segmentCount: Int get() = outline.sourceSegmentCount
}

/** Projects accepted samples through the shared outline and analysis rules without persistence. */
object RecordedTrackProjector {
    @JvmOverloads
    fun project(
        samples: List<RecordedSample>,
        maxDisplayPoints: Int = TrackOutlineBuilder.DEFAULT_MAX_DISPLAY_POINTS,
        confirmSegmentStarts: Boolean = false,
        guardContinuousJumps: Boolean = confirmSegmentStarts,
        fieldTrialMode: FieldTrialMode = FieldTrialMode.NONE,
    ): RecordedTrackProjection {
        val segments = samples.withIndex()
            .groupBy { it.value.segmentIndex }
            .toSortedMap()
            .map { (segmentIndex, indexedSamples) ->
                val points = indexedSamples.mapIndexed { pointIndex, indexed ->
                    val sample = indexed.value
                    TrackPoint(
                        sourceOrder = indexed.index,
                        trackIndex = 0,
                        segmentIndex = segmentIndex,
                        pointIndex = pointIndex,
                        coordinate = Wgs84Coordinate(sample.latitudeDeg, sample.longitudeDeg),
                        elevationM = sample.altitudeM,
                        elevationStatus = if (sample.altitudeM == null) SourceStatus.SOURCE_MISSING else SourceStatus.KNOWN,
                        recordedAt = Instant.ofEpochMilli(sample.capturedAtMsUtc),
                        timeRaw = null,
                        timeStatus = SourceStatus.KNOWN,
                        pressureHpa = sample.pressure?.hpa,
                    )
                }
                TrackSegment(
                    trackIndex = 0,
                    segmentIndex = segmentIndex,
                    sourceOrder = indexedSamples.first().index,
                    points = points,
                )
            }
        val track = Track(
            sourceSha256 = "",
            originalName = null,
            segments = segments,
            sourceTrackCount = if (segments.isEmpty()) 0 else 1,
            qualityFlags = emptySet(),
        )
        // Replay only the already durable snapshot. Never defer journal writes or change sequence.
        // Legacy snapshots outside the current candidate policy retain their original display.
        val validator = RecordedSampleValidator()
        val policy = HikingRecordingQualityPolicy.create()
        val eligible = samples.withIndex().all { (index, sample) ->
            validator.decide(sample, samples.getOrNull(index - 1), policy).status == SampleDecisionStatus.ACCEPTED
        }
        val trial = if (fieldTrialMode == FieldTrialMode.NONE) null else FieldTrialCandidates.evaluate(samples, fieldTrialMode)
        val confirmedSequences = if (trial != null) trial.selectedSequences else if (eligible) {
            val gate = RecordingRecoveryConfirmation(confirmSegmentStarts, guardContinuousJumps)
            samples.flatMap { gate.observe(it, it.elapsedRealtimeNanos).confirmedSamples }
                .mapTo(HashSet()) { it.sequence }
        } else samples.mapTo(HashSet()) { it.sequence }
        val displaySource = track.copy(segments = track.segments.map { segment ->
            segment.copy(points = segment.points.filter { samples[it.sourceOrder].sequence in confirmedSequences })
        })
        val unconfirmedCount = if (trial != null) 0 else samples.count { it.sequence !in confirmedSequences }
        // Legacy/unassessed snapshots must never look like a clean current-policy assessment.
        val distanceAudit = if (trial == null && eligible && confirmSegmentStarts && guardContinuousJumps) {
            auditRecordedDistance(track, samples, confirmedSequences)
        } else null
        val breakBefore: (TrackPoint, TrackPoint) -> Boolean = { a, b ->
            val from = samples[a.sourceOrder].elapsedRealtimeNanos
            val to = samples[b.sourceOrder].elapsedRealtimeNanos
            b.sourceOrder != a.sourceOrder + 1 || to <= from ||
                to - from > MapDisplayTrackBuilder.MAX_CONTINUOUS_INTERVAL_SECONDS * 1_000_000_000L
        }
        val outline = TrackOutlineBuilder.build(displaySource, maxDisplayPoints, breakBefore = breakBefore).copy(
            sourcePointCount = samples.size,
            sourceSegmentCount = track.segments.count { it.points.isNotEmpty() },
            recoveryUnconfirmedPointCount = unconfirmedCount,
            recordedDistanceAudit = distanceAudit,
        )
        val metrics = if (samples.size > 1 && samples.all { it.pressure != null }) analyzeRecordedTrack(track).metrics
            else TrackAnalyzer().analyze(track).metrics
        return RecordedTrackProjection(
            outline = outline,
            fieldTrialSelection = trial,
            distance = metrics.getValue("distance"),
            totalTime = metrics.getValue("total_time"),
            minimumAltitude = metrics.getValue("minimum_altitude"),
            maximumAltitude = metrics.getValue("maximum_altitude"),
            elevationGain = metrics.getValue("elevation_gain"),
            // If every segment endpoint cannot fit the map budget, retain the local outline.
            // Live recording continuity uses the original monotonic observation times, not UTC.
            displayTrack = MapDisplayTrackBuilder.buildOrNull(displaySource, maxDisplayPoints, breakBefore)?.copy(
                sourcePointCount = samples.size,
                recoveryUnconfirmedPointCount = unconfirmedCount,
                recordedDistanceAudit = distanceAudit,
            ),
            followingTrack = if (distanceAudit != null && trial == null)
                MapDisplayTrackBuilder.splitForDisplay(displaySource, breakBefore).first else null,
        )
    }
}
