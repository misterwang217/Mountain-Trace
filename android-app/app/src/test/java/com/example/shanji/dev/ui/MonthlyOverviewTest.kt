package com.example.shanji.dev.ui

import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

class MonthlyOverviewTest {
    @Test fun estimatedClimbRemainsLabelledInAllMonthAndFilteredSummaries() {
        val estimated = saved(metrics = mapOf("elevation_gain" to Metric.known(10.0, "m", 1.0, "estimated")))
        val legacy = saved(metrics = mapOf("elevation_gain" to Metric.known(20.0, "m")))
        val missing = saved(metrics = emptyMap())
        val excluded = estimated.copy(asset = estimated.asset.copy(state = "corrupt"))
        val records = listOf(estimated, legacy, missing, excluded)
        listOf(activityOverview(records), activityOverview(records, october)).forEach { overview ->
            val gain = overview.metrics.getValue("elevation_gain")
            assertEquals(30.0, gain.value!!, 0.0)
            assertEquals(1, gain.estimatedCount)
            assertEquals(1, gain.unknownCount)
            val text = overviewMetricText(gain, "elevation_gain")
            assertTrue(text.contains("2/3"))
            assertTrue(text.contains("含 1 项估计值"))
        }
        val filtered = historySelectionSummaryText(records, "全部日期", "全部来源", false, false)
        assertTrue(filtered.contains("含 1 项估计值"))
        val sum = sumKnown(listOf(estimated.summary.metrics["elevation_gain"], legacy.summary.metrics["elevation_gain"], null))
        assertEquals(1, sum.estimatedCount)
        assertTrue(totalText(sum, "elevation_gain").contains("含 1 项估计值"))
        assertFalse(totalText(sumKnown(listOf(legacy.summary.metrics["elevation_gain"])), "elevation_gain").contains("估计"))
    }
    @Test fun cumulativeTotalsUseSameEligibilityAcrossMonthsAndRetainUndatedHistory() {
        val records = listOf(saved(), saved("2026-09-01"), saved("bad-date"), saved(assetState = "corrupt"))
        val total = activityOverview(records)
        assertEquals(3, total.activityCount)
        assertEquals(1, total.excludedCount)
        assertEquals(3000.0, total.metrics.getValue("distance").value!!, 0.001)
        assertEquals("3.0 km", overviewMetricText(total.metrics.getValue("distance"), "distance"))
        assertEquals(1, activityOverview(records, october).activityCount)
        assertEquals(4, records.size)
    }

    @Test fun cumulativePresentationExplainsUnknownPartialAndZero() {
        val total = activityOverview(listOf(saved(), saved(metrics = emptyMap())))
        assertTrue(overviewMetricText(total.metrics.getValue("distance"), "distance").contains("1/2"))
        assertTrue(overviewMetricText(total.metrics.getValue("total_time"), "total_time").startsWith("未知"))
        val zero = activityOverview(listOf(saved(metrics = mapOf("distance" to Metric.known(0.0, "m")))))
        assertEquals("0.0 km", overviewMetricText(zero.metrics.getValue("distance"), "distance"))
        assertTrue(ACTIVITY_STATISTICS_POLICY.contains("原件状态可用"))
    }

    private val october = YearMonth.of(2026, 10)
    private fun saved(date: String = "2026-10-01", origin: String = "gpx_import", assetState: String = "ready",
        metrics: Map<String, Metric> = mapOf("distance" to Metric.known(1000.0, "m")),
        status: SummaryStatus = SummaryStatus.PARTIAL): SavedActivity {
        val activity = ActivityRow("id-$date-$origin", "asset", "summary", date, "source_time", "date", null,
            null, null, 0, 0, origin = origin)
        val asset = AssetRow("asset", "content", "tracks/a.gpx", "0".repeat(64), 1, "route.gpx", 0, 0, state = assetState)
        val summary = TrackSummary("0".repeat(64), "parser", "contract", "{}", "hash", status, metrics,
            1, 1, 1, 0.0, 0.0, emptySet())
        return SavedActivity(activity, asset, summary)
    }

    @Test fun monthParsingHandlesYearBoundaryLeapDatesAndMalformedValues() {
        assertEquals(YearMonth.of(2025, 12), activityMonth("2025-12-31"))
        assertEquals(YearMonth.of(2024, 2), activityMonth("2024-02-29"))
        assertNull(activityMonth("2026-02-29"))
        assertNull(activityMonth("2026-10-garbage"))
        assertNull(activityMonth(""))
    }

    @Test fun monthCombinesWithSearchAndSourceAndAllMonthsKeepsInvalidDates() {
        val records = listOf(saved(), saved(origin = "gps_recording"), saved("2026-09-30"), saved("bad-date"))
        assertEquals(2, filterActivities(records, "route", ActivitySourceFilter.ALL, october).size)
        assertEquals(1, filterActivities(records, "route", ActivitySourceFilter.PHONE, october).size)
        assertTrue(filterActivities(records, "not-found", ActivitySourceFilter.ALL, october).isEmpty())
        assertEquals(4, filterActivities(records, "", ActivitySourceFilter.ALL).size)
    }

    @Test fun metricsCountUnknownSeparatelyAndRetainKnownZeroAndPartial() {
        val records = listOf(saved(metrics = mapOf("distance" to Metric.known(0.0, "m"))),
            saved(metrics = mapOf("distance" to Metric.known(500.0, "m", 0.5, "partial"))),
            saved(metrics = mapOf("distance" to Metric.missing("m", "missing", "missing"))))
        val overview = activityOverview(records, october)
        assertEquals(3, overview.activityCount)
        val distance = overview.metrics.getValue("distance")
        assertEquals(500.0, distance.value!!, 0.001)
        assertEquals(2, distance.knownCount)
        assertEquals(1, distance.unknownCount)
        assertTrue(distance.partial)
        assertNull(overview.metrics.getValue("total_time").value)
        assertEquals(3, overview.metrics.getValue("total_time").unknownCount)
    }

    @Test fun unavailableFilesUnfinishedAndArchivedStayInHistoryButNotTotals() {
        val ready = saved()
        val records = listOf(ready, saved(assetState = "missing"), saved(assetState = "corrupt"),
            ready.copy(activity = ready.activity.copy(state = "recording")),
            ready.copy(activity = ready.activity.copy(archivedAtMs = 1)), saved("2026-09-30"))
        val overview = activityOverview(records, october)
        assertEquals(1, overview.activityCount)
        assertEquals(4, overview.excludedCount)
        assertEquals(6, records.size)
        assertEquals(5, filterActivities(records, "", ActivitySourceFilter.ALL, october).size)
    }

    @Test fun failedSummariesAndWrongUnitsCannotContributeInventedTotals() {
        val records = listOf(saved(status = SummaryStatus.CALCULATION_FAILED),
            saved(status = SummaryStatus.UNAVAILABLE), saved(metrics = mapOf("distance" to Metric.known(2.0, "km"))))
        val total = activityOverview(records, october).metrics.getValue("distance")
        assertNull(total.value)
        assertEquals(0, total.knownCount)
        assertEquals(3, total.unknownCount)
    }

    @Test fun emptyMonthAndFallbackGroupingAreExplicit() {
        val fallback = saved().let { it.copy(activity = it.activity.copy(dateSource = "imported_on")) }
        assertEquals(1, activityOverview(listOf(fallback), october).fallbackDateCount)
        val empty = activityOverview(listOf(fallback), YearMonth.of(2026, 11))
        assertEquals(0, empty.activityCount)
        assertNull(empty.metrics.getValue("distance").value)
    }

    @Test fun yearFilterIncludesAllMonthsAndExcludesAdjacentYearBoundaries() {
        val records = listOf(saved("2025-12-31"), saved("2026-01-01"), saved("2026-12-31"), saved("2027-01-01"))
        val result = filterActivities(records, "", ActivitySourceFilter.ALL, year = 2026)
        assertEquals(listOf("2026-01-01", "2026-12-31"), result.map { it.activity.dateLocal })
        assertEquals(2_000.0, activityOverview(result).metrics.getValue("distance").value!!, 0.0)
    }

    @Test fun yearMonthSourceAndSavedNotesAreAnIntersection() {
        val records = listOf(saved("2026-10-04", "gps_recording"), saved("2026-10-04"),
            saved("2026-09-04", "gps_recording"), saved("2025-10-04", "gps_recording"))
            .map { it.copy(activity = it.activity.copy(notes = "内环补水")) }
        val result = filterActivities(records, "补水", ActivitySourceFilter.PHONE, october, 2026)
        assertEquals(1, result.size)
        assertEquals("2026-10-04", result.single().activity.dateLocal)
        assertTrue(filterActivities(records, "补水", ActivitySourceFilter.PHONE, october, 2025).isEmpty())
        assertTrue(filterActivities(records, "不存在", ActivitySourceFilter.PHONE, october, 2026).isEmpty())
    }

    @Test fun unknownDatesStayInAllYearsWithoutInventingYearFromCreatedTime() {
        val records = listOf(saved("bad-date"), saved("2026-02-29"), saved("2024-02-29"), saved("2026-10-04"))
        assertEquals(records, filterActivities(records, "", ActivitySourceFilter.ALL))
        assertEquals(1, filterActivities(records, "", ActivitySourceFilter.ALL, year = 2026).size)
        assertEquals("2024-02-29", filterActivities(records, "", ActivitySourceFilter.ALL, year = 2024).single().activity.dateLocal)
    }

    @Test fun yearSelectionRetainsUnavailableHistoryButOverviewExcludesIt() {
        val records = listOf(saved(), saved(assetState = "missing"), saved("2025-10-01"))
        val matched = filterActivities(records, "", ActivitySourceFilter.ALL, year = 2026)
        assertEquals(2, matched.size)
        assertEquals(1, activityOverview(matched).activityCount)
        assertEquals(1, activityOverview(matched).excludedCount)
    }

    @Test fun clearingYearRestoresAllRecordsAndSortingDoesNotWriteDates() {
        val records = listOf(saved("2025-01-01"), saved("2026-10-01"), saved("bad-date"))
        val snapshot = records.toList()
        assertEquals(1, filterActivities(records, "", ActivitySourceFilter.ALL, year = 2026).size)
        assertEquals(records, filterActivities(records, "", ActivitySourceFilter.ALL, year = null))
        assertEquals(snapshot, records)
        assertEquals(listOf("2026-10-01", "2025-01-01", "bad-date"),
            sortActivities(filterActivities(records, "", ActivitySourceFilter.ALL), ActivityHistorySort.DATE_NEWEST)
                .map { it.activity.dateLocal })
    }
}
