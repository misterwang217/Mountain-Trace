package com.example.shanji.dev.ui

import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

class ActivityHistorySortTest {
    private fun saved(id: String, date: String = "2026-10-01", metrics: Map<String, Metric> = emptyMap(),
        status: SummaryStatus = SummaryStatus.PARTIAL, origin: String = "gpx_import",
        assetState: String = "ready"): SavedActivity {
        val activity = ActivityRow(id, "asset", "summary", date, "source_time", "date", null,
            null, null, 0, 0, origin = origin)
        val asset = AssetRow("asset", "content", "tracks/a.gpx", "0".repeat(64), 1, "route.gpx", 0, 0, state = assetState)
        val summary = TrackSummary("0".repeat(64), "parser", "contract", "{}", "hash", status, metrics,
            1, 1, 1, 0.0, 0.0, emptySet())
        return SavedActivity(activity, asset, summary)
    }
    private fun ids(items: List<SavedActivity>) = items.map { it.activity.id }

    @Test fun defaultAndEmptyPreserveInput() {
        val items = mutableListOf(saved("a"), saved("b"))
        assertEquals(listOf("a", "b"), ids(sortActivities(items, ActivityHistorySort.DEFAULT)))
        assertTrue(sortActivities(emptyList(), ActivityHistorySort.DISTANCE).isEmpty())
        sortActivities(items, ActivityHistorySort.DATE_NEWEST)
        assertEquals(listOf("a", "b"), ids(items))
    }

    @Test fun validDatesSortBothWaysWithInvalidDatesLastAndTiesStable() {
        val items = listOf(saved("bad", "2026-02-30"), saved("old", "2024-02-29"),
            saved("new1", "2026-12-01"), saved("empty", ""), saved("new2", "2026-12-01"))
        assertEquals(listOf("new1", "new2", "old", "bad", "empty"), ids(sortActivities(items, ActivityHistorySort.DATE_NEWEST)))
        assertEquals(listOf("old", "new1", "new2", "bad", "empty"), ids(sortActivities(items, ActivityHistorySort.DATE_OLDEST)))
    }

    @Test fun allThreeMetricsSortDescendingWithZeroKnownAndStableTies() {
        for ((sort, key, unit) in listOf(Triple(ActivityHistorySort.DISTANCE, "distance", "m"),
            Triple(ActivityHistorySort.ELEVATION_GAIN, "elevation_gain", "m"),
            Triple(ActivityHistorySort.TOTAL_TIME, "total_time", "s"))) {
            val items = listOf(saved("zero", metrics = mapOf(key to Metric.known(0.0, unit))), saved("unknown"),
                saved("high1", metrics = mapOf(key to Metric.known(100.0, unit))),
                saved("high2", metrics = mapOf(key to Metric.known(100.0, unit))))
            assertEquals(listOf("high1", "high2", "zero", "unknown"), ids(sortActivities(items, sort)))
        }
    }

    @Test fun invalidMetricsAndFailedSummariesAreUnknownNotZero() {
        val known = mapOf("distance" to Metric.known(100.0, "m"))
        val items = listOf(saved("negative", metrics = mapOf("distance" to Metric.known(-1.0, "m"))),
            saved("unit", metrics = mapOf("distance" to Metric.known(99.0, "km"))),
            saved("missing", metrics = mapOf("distance" to Metric.missing("m", "missing", "missing"))),
            saved("failed", metrics = known, status = SummaryStatus.CALCULATION_FAILED),
            saved("unavailable", metrics = known, status = SummaryStatus.UNAVAILABLE),
            saved("zero", metrics = mapOf("distance" to Metric.known(0.0, "m"))))
        assertEquals(listOf("zero", "negative", "unit", "missing", "failed", "unavailable"),
            ids(sortActivities(items, ActivityHistorySort.DISTANCE)))
    }

    @Test fun damagedOriginalHistoryRemainsAndFilterCombinesWithSort() {
        val items = listOf(saved("older", "2026-09-01"), saved("phone", origin = "gps_recording"),
            saved("corrupt", metrics = mapOf("distance" to Metric.known(25.0, "m")), assetState = "corrupt"),
            saved("missing", metrics = mapOf("distance" to Metric.known(50.0, "m")), assetState = "missing"))
        val filtered = filterActivities(items, "route", ActivitySourceFilter.GPX_IMPORT, YearMonth.of(2026, 10))
        assertEquals(listOf("missing", "corrupt"), ids(sortActivities(filtered, ActivityHistorySort.DISTANCE)))
        assertEquals(listOf("older", "phone", "corrupt", "missing"), ids(items))
    }

    @Test fun allThreeAscendingMetricsKeepZeroTiesAndUnknownLast() {
        for ((sort, key, unit) in listOf(Triple(ActivityHistorySort.DISTANCE_SHORTEST, "distance", "m"),
            Triple(ActivityHistorySort.ELEVATION_GAIN_LEAST, "elevation_gain", "m"),
            Triple(ActivityHistorySort.TOTAL_TIME_SHORTEST, "total_time", "s"))) {
            val items = listOf(saved("unknown"), saved("high", metrics = mapOf(key to Metric.known(100.0, unit))),
                saved("low1", metrics = mapOf(key to Metric.known(5.0, unit))),
                saved("zero", metrics = mapOf(key to Metric.known(0.0, unit))),
                saved("low2", metrics = mapOf(key to Metric.known(5.0, unit))))
            assertEquals(listOf("zero", "low1", "low2", "high", "unknown"), ids(sortActivities(items, sort)))
            assertEquals(listOf("unknown", "high", "low1", "zero", "low2"), ids(items))
        }
    }

    @Test fun ascendingRejectsNegativeWrongUnitAndFailedMetrics() {
        for ((sort, key, unit) in listOf(Triple(ActivityHistorySort.DISTANCE_SHORTEST, "distance", "m"),
            Triple(ActivityHistorySort.ELEVATION_GAIN_LEAST, "elevation_gain", "m"),
            Triple(ActivityHistorySort.TOTAL_TIME_SHORTEST, "total_time", "s"))) {
            val items = listOf(saved("negative", metrics = mapOf(key to Metric.known(-1.0, unit))),
                saved("unit", metrics = mapOf(key to Metric.known(0.0, "km"))),
                saved("failed", metrics = mapOf(key to Metric.known(0.0, unit)), status = SummaryStatus.CALCULATION_FAILED),
                saved("unavailable", metrics = mapOf(key to Metric.known(0.0, unit)), status = SummaryStatus.UNAVAILABLE),
                saved("missing", metrics = mapOf(key to Metric.missing(unit, "missing", "missing"))),
                saved("known", metrics = mapOf(key to Metric.known(9.0, unit))))
            assertEquals(listOf("known", "negative", "unit", "failed", "unavailable", "missing"),
                ids(sortActivities(items, sort)))
        }
    }

    @Test fun ascendingCombinesYearMonthSourceAndNotesWithoutChangingSummaryOrAsset() {
        val metrics = mapOf("distance" to Metric.known(25.0, "m"))
        val corrupt = saved("corrupt", metrics = metrics, assetState = "corrupt").let {
            it.copy(activity = it.activity.copy(notes = "内环"))
        }
        val missing = saved("missing", metrics = mapOf("distance" to Metric.known(50.0, "m")),
            assetState = "missing").let { it.copy(activity = it.activity.copy(notes = "内环")) }
        val items = listOf(missing, saved("wrongYear", "2025-10-01"), saved("phone", origin = "gps_recording"), corrupt)
        val filtered = filterActivities(items, "内环", ActivitySourceFilter.GPX_IMPORT, YearMonth.of(2026, 10), 2026)
        val sorted = sortActivities(filtered, ActivityHistorySort.DISTANCE_SHORTEST)
        assertEquals(listOf("corrupt", "missing"), ids(sorted))
        assertSame(corrupt, sorted.first())
        assertSame(missing, sorted.last())
        assertEquals(listOf("missing", "wrongYear", "phone", "corrupt"), ids(items))
    }

    @Test fun existingSortNamesRemainResolvableAndNewOptionsAreAvailable() {
        for (name in listOf("DEFAULT", "DATE_NEWEST", "DATE_OLDEST", "DISTANCE", "ELEVATION_GAIN", "TOTAL_TIME")) {
            assertEquals(name, ActivityHistorySort.valueOf(name).name)
        }
        assertEquals(9, ActivityHistorySort.entries.size)
        assertEquals("距离最短", ActivityHistorySort.DISTANCE_SHORTEST.label)
        assertEquals("爬升最少", ActivityHistorySort.ELEVATION_GAIN_LEAST.label)
        assertEquals("时长最短", ActivityHistorySort.TOTAL_TIME_SHORTEST.label)
    }
}
