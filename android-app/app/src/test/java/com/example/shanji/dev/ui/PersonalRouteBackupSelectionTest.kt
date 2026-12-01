package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteBackupSelectionTest {
    private fun row(id: String, title: String = id) =
        PersonalRouteRow(id, title, 1, byteArrayOf(1, 2), "a".repeat(64), 1, 1)

    @Test fun selectingVisibleRoutesAddsToHiddenChoicesWithoutChangingReferenceOrFilters() {
        val a = row("a", "Hill A")
        val b = row("b", "Hill B")
        val c = row("c", "Other")
        val state = PersonalRouteUiState(loading = false, routes = listOf(a, b, c), selected = c,
            searchQuery = "Hill", sort = PersonalRouteSort.NAME, backupSelectedIds = setOf(c.id))
        val selected = state.withVisibleRoutesSelectedForBackup()
        assertEquals(setOf(a.id, b.id, c.id), selected.backupSelectedIds)
        assertSame(c, selected.selected)
        assertEquals("Hill", selected.searchQuery)
        assertEquals(PersonalRouteSort.NAME, selected.sort)
        assertEquals(PersonalRouteSourceFilter.ALL, selected.sourceFilter)
        assertEquals(setOf(a.id, c.id), selected.withBackupSelectionToggled(b.id).backupSelectedIds)
        assertSame(selected, selected.withBackupSelectionToggled("missing"))
        assertEquals(state.copy(backupSelectedIds = emptySet()), selected.withBackupSelectionCleared())
    }

    @Test fun refreshPruningKeepsHiddenAndChangedExistingIdsAndRemovesOnlyMissingRows() {
        val hidden = row("hidden")
        val changed = row("changed").copy(title = "Renamed", revision = 2)
        val ids = setOf(hidden.id, changed.id, "deleted")
        assertEquals(setOf(hidden.id, changed.id), prunePersonalRouteBackupSelection(ids, listOf(hidden, changed)))
        val state = PersonalRouteUiState(routes = listOf(hidden, changed), selected = hidden,
            searchQuery = "no match", backupSelectedIds = ids)
        assertTrue(state.visibleRoutes.isEmpty())
        assertEquals(setOf(hidden.id, changed.id), prunePersonalRouteBackupSelection(state.backupSelectedIds, state.routes))
        assertTrue(prunePersonalRouteBackupSelection(ids, emptyList()).isEmpty())
    }

    @Test fun requestOwnsBytesAndDetectsRenameContentOrDeletionWithoutRejectingOtherRows() {
        val original = row("chosen")
        val other = row("other")
        val request = PersonalRouteBackupRequest(listOf(original))
        assertEquals(1, request.count)
        assertTrue(request.isCurrent(listOf(original, other.copy(title = "Unselected changed"))))
        assertFalse(request.isCurrent(listOf(original.copy(title = "Same revision rename"), other)))
        assertFalse(request.isCurrent(listOf(original.copy(gpxBytes = byteArrayOf(3)), other)))
        assertFalse(request.isCurrent(listOf(other)))
        original.gpxBytes.fill(9)
        assertArrayEquals(byteArrayOf(1, 2), request.routes.single().gpxBytes)
        assertFalse(request.isCurrent(listOf(original)))
        assertThrows(UnsupportedOperationException::class.java) {
            (request.routes as MutableList<PersonalRouteRow>).clear()
        }
        assertThrows(IllegalArgumentException::class.java) { PersonalRouteBackupRequest(emptyList()) }
    }
}
