package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow

enum class PersonalRouteSourceFilter(val label: String) {
    ALL("全部"), LOCAL_GPX("本机 GPX"), COMMUNITY("社区来源"), UNKNOWN("来源未知"),
}

private val SOURCE_DIGEST = Regex("[0-9a-f]{64}")

/** Classifies saved origin only; editing current bytes does not change community provenance. */
internal fun personalRouteSource(row: PersonalRouteRow): PersonalRouteSourceFilter = when {
    row.sourceRouteId == null && row.sourceVersionId == null && row.sourceSha256 == null -> PersonalRouteSourceFilter.LOCAL_GPX
    !row.sourceRouteId.isNullOrBlank() && !row.sourceVersionId.isNullOrBlank() &&
        row.sourceSha256?.let(SOURCE_DIGEST::matches) == true -> PersonalRouteSourceFilter.COMMUNITY
    else -> PersonalRouteSourceFilter.UNKNOWN
}

internal fun filterPersonalRoutes(rows: List<PersonalRouteRow>, filter: PersonalRouteSourceFilter): List<PersonalRouteRow> =
    if (filter == PersonalRouteSourceFilter.ALL) rows else rows.filter { personalRouteSource(it) == filter }
