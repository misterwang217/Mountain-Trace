package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import java.util.Collections

/** Export selection is independent of the single reference used by the next recording. */
internal fun PersonalRouteUiState.withBackupSelectionToggled(id: String): PersonalRouteUiState {
    if (routes.none { it.id == id }) return this
    val ids = if (id in backupSelectedIds) backupSelectedIds - id else backupSelectedIds + id
    return copy(backupSelectedIds = ids)
}

internal fun PersonalRouteUiState.withVisibleRoutesSelectedForBackup(): PersonalRouteUiState =
    copy(backupSelectedIds = backupSelectedIds + visibleRoutes.map { it.id })

internal fun PersonalRouteUiState.withBackupSelectionCleared(): PersonalRouteUiState =
    copy(backupSelectedIds = emptySet())

internal fun prunePersonalRouteBackupSelection(ids: Set<String>, rows: List<PersonalRouteRow>): Set<String> =
    ids.intersect(rows.mapTo(HashSet()) { it.id })

/** The confirmation owns a snapshot, not aliases of mutable GPX arrays from the current list. */
internal class PersonalRouteBackupRequest(rows: List<PersonalRouteRow>) {
    val routes: List<PersonalRouteRow> = Collections.unmodifiableList(rows.map {
        it.copy(gpxBytes = it.gpxBytes.copyOf())
    })
    val count: Int get() = routes.size

    init { require(rows.isNotEmpty()) }

    fun isCurrent(rows: List<PersonalRouteRow>): Boolean {
        val current = rows.associateBy { it.id }
        return routes.all { expected ->
            current[expected.id]?.let { row ->
                row.copy(gpxBytes = expected.gpxBytes) == expected &&
                    row.gpxBytes.contentEquals(expected.gpxBytes)
            } == true
        }
    }
}
