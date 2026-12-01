package com.example.shanji.dev.data

import com.example.shanji.dev.domain.track.MetricStatus
import com.example.shanji.dev.domain.track.SummaryStatus
import com.example.shanji.dev.domain.track.TrackSummary
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class SummaryCodecCompletenessTest {
    private fun incomplete() = SummaryCodec.encode(TrackSummary("a".repeat(64), "fixture", "fixture", "{}",
        "b".repeat(64), SummaryStatus.UNAVAILABLE, emptyMap(), 3, 1, 1, 0.0, 1.0, emptySet(), "fixture", "fixture"))

    @Test fun existingIncompleteSummaryRemainsReadableWithoutInventingNumbers() {
        val text = incomplete()
        val summary = SummaryCodec.decode(text)
        assertEquals(8, summary.metrics.size)
        summary.metrics.values.forEach { assertEquals(MetricStatus.MISSING, it.status); assertNull(it.value) }
        assertEquals("m", summary.metrics.getValue("distance").unit)
        assertEquals(SummaryStatus.UNAVAILABLE, summary.status)
        assertTrue(org.json.JSONObject(text).getJSONObject("metrics").length() == 0)
    }

    @Test fun restoreRejectsIncompleteButAcceptsExplicitMissingMetrics() {
        assertThrows(IllegalArgumentException::class.java) { SummaryCodec.decode(incomplete(), true) }
        val complete = SummaryCodec.encode(SummaryCodec.decode(incomplete()))
        assertEquals(8, SummaryCodec.decode(complete, true).metrics.size)
    }
}
