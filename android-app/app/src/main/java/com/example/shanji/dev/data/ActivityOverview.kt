package com.example.shanji.dev.data

import com.example.shanji.dev.domain.track.MetricStatus
import com.example.shanji.dev.domain.track.SummaryStatus
import java.time.LocalDate
import java.time.YearMonth

data class ActivityMetricTotal(val value: Double?, val knownCount: Int, val unknownCount: Int, val partial: Boolean,
    val estimatedCount: Int = 0)
data class ActivityOverview(
    val activityCount: Int,
    val excludedCount: Int,
    val fallbackDateCount: Int,
    val metrics: Map<String, ActivityMetricTotal>,
)

fun activityMonth(dateLocal: String): YearMonth? = runCatching {
    YearMonth.from(LocalDate.parse(dateLocal))
}.getOrNull()

/** Aggregates a loaded archive snapshot without changing records or replacing unknowns with zero. */
fun activityOverview(activities: List<SavedActivity>, month: YearMonth? = null): ActivityOverview {
    val inMonth = if (month == null) activities else activities.filter { activityMonth(it.activity.dateLocal) == month }
    val included = inMonth.filter {
        it.activity.state == "completed" && it.activity.archivedAtMs == null && it.asset.state == "ready"
    }
    val metrics = mapOf("distance" to "m", "elevation_gain" to "m", "total_time" to "s").mapValues { (key, unit) ->
        val known = included.filter {
            it.summary.status != SummaryStatus.UNAVAILABLE && it.summary.status != SummaryStatus.CALCULATION_FAILED
        }.mapNotNull { it.summary.metrics[key] }.filter {
            it.status == MetricStatus.KNOWN && it.unit == unit && it.value != null && it.value >= 0
        }
        ActivityMetricTotal(
            known.takeIf { it.isNotEmpty() }?.sumOf { checkNotNull(it.value) },
            known.size, included.size - known.size, known.any { it.quality == "partial" },
            known.count { it.quality == "estimated" },
        )
    }
    return ActivityOverview(included.size, inMonth.size - included.size,
        included.count { it.activity.dateSource == "imported_on" || it.activity.dateSource == "recorded_on" }, metrics)
}
