package com.example.shanji.dev.ui

import androidx.compose.runtime.saveable.listSaver

internal fun activityEditDraftSaver(activityId: String, savedTitle: String, savedNotes: String) =
    listSaver<ActivityEditDraft, String>(
        save = { listOf(activityId, it.title, it.notes, it.savedTitle, it.savedNotes) },
        restore = { values ->
            // The mutable-state saver can wrap a null restoration in a non-null state.
            // A different activity's restored payload must initialize this activity instead.
            if (values.size == 5 && values[0] == activityId) {
                ActivityEditDraft(values[1], values[2], values[3], values[4])
            } else {
                ActivityEditDraft(savedTitle, savedNotes, savedTitle, savedNotes)
            }
        },
    )

/** Keeps independent title and note edits while either saved field refreshes. */
data class ActivityEditDraft(
    val title: String,
    val notes: String,
    val savedTitle: String,
    val savedNotes: String,
) {
    val titleChanged: Boolean get() = title.trim() != savedTitle
    val notesChanged: Boolean get() = notes.ifBlank { "" } != savedNotes.ifBlank { "" }
    val hasChanges: Boolean get() = titleChanged || notesChanged

    fun reconcile(savedTitle: String, savedNotes: String): ActivityEditDraft = copy(
        title = if (titleChanged) title else savedTitle,
        notes = if (notesChanged) notes else savedNotes,
        savedTitle = savedTitle,
        savedNotes = savedNotes,
    )

    fun discard(): ActivityEditDraft = copy(title = savedTitle, notes = savedNotes)
}
