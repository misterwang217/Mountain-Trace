package com.example.shanji.dev.ui

import com.example.shanji.dev.domain.track.Metric
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class RecordMetricFormattingTest {
    @Test fun absentAndMissingFactsNeverBecomeZeroInTheHero() {
        assertEquals("—", recordDistanceHeadline(null))
        assertEquals("—", recordTimeHeadline(Metric.missing("s", "missing_time", "No source time")))
        assertEquals("—", recordDistanceHeadline(Metric.missing("m", "unavailable", "Unavailable")))
        assertEquals("0.00 km", recordDistanceHeadline(Metric.known(0.0, "m")))
        assertEquals("00:00:00", recordTimeHeadline(Metric.known(0.0, "s")))
    }

    @Test fun unitConversionOnlyChangesPresentationAndDoesNotMutateTheMetric() {
        val metric = Metric.known(8420.0, "m", coverage = 0.5, quality = "partial")
        assertEquals("8.42 km", recordDistanceHeadline(metric))
        assertEquals(8420.0, metric.value!!, 0.0)
        assertEquals("partial", metric.quality)
        assertEquals(0.5, metric.coverageRatio!!, 0.0)
    }

    @Test fun durationKeepsHoursBeyondOneDayAndDoesNotFabricateNegativeZero() {
        assertEquals("25:01:01", recordTimeHeadline(Metric.known(90061.0, "s")))
        assertEquals(metricText(Metric.known(-1.0, "s")), recordTimeHeadline(Metric.known(-1.0, "s")))
    }

    @Test fun deviceLocaleCannotChangeUnitInterpretation() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("8.42 km", recordDistanceHeadline(Metric.known(8420.0, "m")))
            assertEquals("01:36:24", recordTimeHeadline(Metric.known(5784.0, "s")))
        } finally { Locale.setDefault(previous) }
    }
}
