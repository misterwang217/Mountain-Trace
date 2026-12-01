package com.example.shanji.dev.ui

import com.example.shanji.dev.data.ActivityRow
import com.example.shanji.dev.data.SavedActivity

internal data class ActivityEditResult(val receipt: ActivityRow?, val history: Result<List<SavedActivity>>)

/** The commit receipt describes the saved row independently from loading the activity list. */
internal fun performActivityEdit(
    commit: () -> ActivityRow?,
    refresh: () -> List<SavedActivity>,
): ActivityEditResult = ActivityEditResult(commit(), runCatching { refresh() })

internal fun applyActivityEditResult(
    state: ImportScreenState,
    result: ActivityEditResult,
    savedMessage: String,
    conflictMessage: String,
): ImportScreenState = state.copy(
    busy = false,
    progress = "",
    activities = result.history.getOrElse {
        state.activities.map { saved ->
            result.receipt?.takeIf { it.id == saved.activity.id }?.let { saved.copy(activity = it) } ?: saved
        }
    },
    message = if (result.receipt != null) savedMessage else null,
    error = when {
        result.receipt == null -> conflictMessage
        result.history.isFailure -> "内容已保存，但活动列表未能刷新；请重新检查本地档案。"
        else -> null
    },
)
