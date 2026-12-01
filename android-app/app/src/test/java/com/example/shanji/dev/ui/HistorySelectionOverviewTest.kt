package com.example.shanji.dev.ui

import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

/** Exercises the existing filter -> full-snapshot aggregation chain used by the new card. */
class HistorySelectionOverviewTest {
    @Test fun copiedSummaryUsesEveryMatchBeyondTwentyVisibleItemsAndOmitsPrivateMetadata() {
        val records = (1..25).map { item("PRIVATE_TITLE_$it", notes = "PRIVATE_NOTES") }
        val text = historySelectionSummaryText(records, "2026-09-30 至 2026-10-08", "手机记录", true, false)
        assertTrue(text.contains("匹配 25 项"))
        assertTrue(text.contains("25.0 km"))
        assertTrue(text.contains("有数值 25 项，未知 0 项"))
        assertTrue(text.contains("2026-09-30 至 2026-10-08"))
        assertTrue(text.contains("已应用文字搜索"))
        assertFalse(text.contains("PRIVATE_TITLE") || text.contains("PRIVATE_NOTES"))
        assertFalse(text.contains("walk.gpx") || text.contains("tracks/"))
        assertFalse(text.contains("刷新尚未完成"))
    }

    @Test fun copiedSummaryPreservesUnknownCountsExcludedActivitiesAndRefreshWarning() {
        val known = item("known")
        val unknown = item("unknown", metrics = emptyMap())
        val missing = item("missing", state = "missing")
        val text = historySelectionSummaryText(listOf(known, unknown, missing), "全部日期", "全部", false, true)
        assertTrue(text.contains("匹配 3 项；可纳入统计 2 项"))
        assertTrue(text.contains("有数值 1 项，未知 1 项"))
        assertTrue(text.contains("1 项未纳入统计"))
        assertTrue(text.contains("刷新尚未完成"))
        assertFalse(text.contains("文字搜索"))
    }

    @Test fun emptyAndEntirelyUnknownSummariesDoNotInventZeroMetrics() {
        for (records in listOf(emptyList(), listOf(item("unknown", metrics = emptyMap())))) {
            val text = historySelectionSummaryText(records, "全部日期", "全部", false, false)
            assertTrue(text.contains("距离：未知"))
            assertTrue(text.contains("累计爬升：未知"))
            assertTrue(text.contains("总时长：未知"))
            assertFalse(text.contains("0.0 km") || text.contains("0.0 小时"))
        }
    }

    @Test fun dateRangeCombinesWithNotesSourceSortAndFullMatchedTotalsWithoutMutatingHistory() {
        val records = listOf(item("a", date = "2026-09-30"), item("b", date = "2026-10-08"),
            item("old", date = "2026-09-29"), item("future", date = "2026-10-09"),
            item("import", origin = "gpx_import"), item("other", notes = "山顶"))
        val snapshot = records.toList()
        val matched = filterActivities(records, "内环", ActivitySourceFilter.PHONE,
            dateRange = parseHistoryDateRange("2026-09-30", "2026-10-08"))
        assertEquals(listOf("b", "a"), sortActivities(matched, ActivityHistorySort.DATE_NEWEST).map { it.activity.id })
        val total = activityOverview(matched)
        assertEquals(2, total.activityCount)
        assertEquals(snapshot, records)
    }

    @Test fun missingOriginalRemainsSearchableInRangeAndClearingBringsUnknownDatesBack() {
        val missing = item("missing", state = "missing", date = "2026-10-08")
        val unknown = item("unknown", date = "not-a-date")
        val records = listOf(missing, unknown)
        val range = parseHistoryDateRange("2026-10-08", "2026-10-08")
        assertEquals(listOf(missing), filterActivities(records, "", ActivitySourceFilter.ALL, dateRange = range))
        assertEquals(records, filterActivities(records, "", ActivitySourceFilter.ALL, dateRange = HistoryDateRange()))
    }

    private val month = YearMonth.of(2026, 10)
    private fun item(id: String, origin: String = "gps_recording", date: String = "2026-10-04",
        notes: String = "内环", metrics: Map<String, Metric> = mapOf(
            "distance" to Metric.known(1_000.0, "m"), "elevation_gain" to Metric.known(20.0, "m"),
            "total_time" to Metric.known(600.0, "s")), state: String = "ready") = SavedActivity(
        ActivityRow(id, id, id, date, "source_time", "date", null, null, null, 0, 0,
            notes = notes, origin = origin),
        AssetRow(id, "key-$id", "tracks/$id.gpx", "0".repeat(64), 1, "walk.gpx", 0, 0, state = state),
        TrackSummary("0".repeat(64), "parser", "contract", "{}", "hash", SummaryStatus.PARTIAL,
            metrics, 1, 1, 1, 0.0, 0.0, emptySet()),
    )

    @Test fun notesMonthAndSourceProduceTotalsOnlyForMatchedActivities() {
        val records = listOf(item("a"), item("b"), item("import", origin = "gpx_import"),
            item("last-month", date = "2026-09-30"), item("other-route", notes = "山顶"))
        val matched = filterActivities(records, "内环", ActivitySourceFilter.PHONE, month)
        val overview = activityOverview(matched)
        assertEquals(2, overview.activityCount)
        assertEquals(2_000.0, overview.metrics.getValue("distance").value!!, 0.0)
        assertEquals(40.0, overview.metrics.getValue("elevation_gain").value!!, 0.0)
        assertEquals(1_200.0, overview.metrics.getValue("total_time").value!!, 0.0)
    }

    @Test fun moreThanOneVisiblePageStillContributesAllMatchedActivities() {
        val records = List(45) { item("$it") }
        val matched = filterActivities(records, "内环", ActivitySourceFilter.ALL)
        val overview = activityOverview(matched)
        assertEquals(45, matched.size)
        assertEquals(45, overview.activityCount)
        assertEquals(45_000.0, overview.metrics.getValue("distance").value!!, 0.0)
        assertNotEquals(activityOverview(matched.take(20)), overview)
    }

    @Test fun unavailableUnfinishedAndArchivedRemainMatchedButExcludedFromTotals() {
        val good = item("good")
        val records = listOf(good, item("missing", state = "missing"), item("corrupt", state = "corrupt"),
            item("unfinished").let { it.copy(activity = it.activity.copy(state = "recording")) },
            item("archived").let { it.copy(activity = it.activity.copy(archivedAtMs = 1)) })
        val matched = filterActivities(records, "内环", ActivitySourceFilter.ALL)
        val overview = activityOverview(matched)
        assertEquals(5, matched.size)
        assertEquals(1, overview.activityCount)
        assertEquals(4, overview.excludedCount)
        assertEquals(1_000.0, overview.metrics.getValue("distance").value!!, 0.0)
    }

    @Test fun knownZeroPartialAndUnknownRemainDistinctForEachMetric() {
        val records = listOf(item("zero", metrics = mapOf("distance" to Metric.known(0.0, "m"))),
            item("partial", metrics = mapOf("distance" to Metric.known(500.0, "m", 0.5, "partial"))),
            item("unknown", metrics = emptyMap()))
        val overview = activityOverview(filterActivities(records, "内环", ActivitySourceFilter.ALL))
        val distance = overview.metrics.getValue("distance")
        assertEquals(ActivityMetricTotal(500.0, 2, 1, true), distance)
        assertTrue(overviewMetricText(distance, "distance").contains("2/3"))
        assertEquals(ActivityMetricTotal(null, 0, 3, false), overview.metrics.getValue("total_time"))
        assertTrue(overviewMetricText(overview.metrics.getValue("total_time"), "total_time").startsWith("未知"))
    }

    @Test fun emptyResultsHaveNoInventedZeroTotals() {
        val overview = activityOverview(filterActivities(listOf(item("a")), "不存在", ActivitySourceFilter.ALL))
        assertEquals(0, overview.activityCount)
        assertTrue(overview.metrics.values.all { it.value == null && it.knownCount == 0 && it.unknownCount == 0 })
    }

    @Test fun sortingAndClearingFiltersDoNotMutateRecordsOrChangeMatchingTotals() {
        val records = listOf(item("a"), item("b", notes = "山顶"), item("c", date = "bad-date"))
        val snapshot = records.toList()
        val matched = filterActivities(records, "内环", ActivitySourceFilter.ALL)
        val total = activityOverview(matched)
        ActivityHistorySort.entries.forEach { assertEquals(total, activityOverview(sortActivities(matched, it))) }
        assertEquals(activityOverview(records), activityOverview(filterActivities(records, "", ActivitySourceFilter.ALL)))
        assertEquals(snapshot, records)
    }

    @Test fun fallbackDatesAreCountedOnlyAmongEligibleMatchedRecords() {
        val imported = item("a").let { it.copy(activity = it.activity.copy(dateSource = "imported_on")) }
        val recorded = item("b").let { it.copy(activity = it.activity.copy(dateSource = "recorded_on")) }
        val excluded = item("c", state = "missing").let { it.copy(activity = it.activity.copy(dateSource = "imported_on")) }
        val overview = activityOverview(filterActivities(listOf(imported, recorded, excluded), "内环", ActivitySourceFilter.ALL, month))
        assertEquals(2, overview.fallbackDateCount)
        assertEquals(1, overview.excludedCount)
    }
}
