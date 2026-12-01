package com.example.shanji.dev.ui

import com.example.shanji.dev.data.SavedActivity

/** Filters saved picker metadata only; original order and activity identities remain unchanged. */
internal fun mapActivityChoices(
    activities: List<SavedActivity>,
    query: String,
    source: ActivitySourceFilter,
): List<SavedActivity> = activities.filter { item ->
    activityMatchesFilter(item.activity.title, item.asset.originalName, item.activity.origin,
        query, source, notes = null)
}
