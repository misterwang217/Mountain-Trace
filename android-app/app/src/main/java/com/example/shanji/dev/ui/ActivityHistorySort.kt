package com.example.shanji.dev.ui

import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.domain.track.MetricStatus
import com.example.shanji.dev.domain.track.SummaryStatus
import java.time.LocalDate

enum class ActivityHistorySort(val label: String) {
    DEFAULT("默认顺序"), DATE_NEWEST("日期最新"), DATE_OLDEST("日期最早"),
    DISTANCE("距离最长"), ELEVATION_GAIN("爬升最多"), TOTAL_TIME("时长最长"),
    DISTANCE_SHORTEST("距离最短"), ELEVATION_GAIN_LEAST("爬升最少"), TOTAL_TIME_SHORTEST("时长最短"),
}

/** Sorts historical summaries only; an unavailable original never removes an activity. */
internal fun sortActivities(items: List<SavedActivity>, sort: ActivityHistorySort): List<SavedActivity> {
    if (sort == ActivityHistorySort.DEFAULT) return items
    if (sort == ActivityHistorySort.DATE_NEWEST || sort == ActivityHistorySort.DATE_OLDEST) {
        val dates = items.map { it to runCatching { LocalDate.parse(it.activity.dateLocal) }.getOrNull() }
        return dates.sortedWith(Comparator { a, b ->
            compareKnownLast(a.second, b.second, sort == ActivityHistorySort.DATE_NEWEST)
        }).map { it.first }
    }
    val (key, unit) = when (sort) {
        ActivityHistorySort.DISTANCE, ActivityHistorySort.DISTANCE_SHORTEST -> "distance" to "m"
        ActivityHistorySort.ELEVATION_GAIN, ActivityHistorySort.ELEVATION_GAIN_LEAST -> "elevation_gain" to "m"
        ActivityHistorySort.TOTAL_TIME, ActivityHistorySort.TOTAL_TIME_SHORTEST -> "total_time" to "s"
        else -> error("Date and default sorts are handled above")
    }
    val descending = sort == ActivityHistorySort.DISTANCE || sort == ActivityHistorySort.ELEVATION_GAIN ||
        sort == ActivityHistorySort.TOTAL_TIME
    val values = items.map { item ->
        val metric = item.summary.metrics[key]
        val value = metric?.value?.takeIf {
            metric != null && item.summary.status != SummaryStatus.UNAVAILABLE &&
                item.summary.status != SummaryStatus.CALCULATION_FAILED &&
                metric.status == MetricStatus.KNOWN && metric.unit == unit && it.isFinite() && it >= 0
        }
        item to value
    }
    return values.sortedWith(Comparator { a, b -> compareKnownLast(a.second, b.second, descending) }).map { it.first }
}

private fun <T : Comparable<T>> compareKnownLast(a: T?, b: T?, descending: Boolean): Int = when {
    a == null && b == null -> 0
    a == null -> 1
    b == null -> -1
    descending -> b.compareTo(a)
    else -> a.compareTo(b)
}
