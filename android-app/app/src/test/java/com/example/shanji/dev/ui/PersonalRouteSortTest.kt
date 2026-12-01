package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteSortTest {
    private fun row(id: String, title: String, created: Long, updated: Long) =
        PersonalRouteRow(id, title, 1, byteArrayOf(1, 2), "synthetic", created, updated)

    @Test fun defaultKeepsRepositoryOrderAndImportOrderUsesCreationNotRenameTime() {
        val renamedOld = row("a", "Old renamed", 1, 30)
        val newer = row("b", "Newer", 10, 20)
        val sameCreation = row("c", "Same creation", 10, 10)
        val rows = listOf(renamedOld, newer, sameCreation)
        val state = PersonalRouteUiState(routes = rows)
        assertSame(rows, state.visibleRoutes)
        assertEquals(listOf(newer, sameCreation, renamedOld),
            state.copy(sort = PersonalRouteSort.RECENTLY_IMPORTED).visibleRoutes)
        assertSame(rows, state.routes)
        assertSame(rows, state.copy(sort = PersonalRouteSort.RECENTLY_UPDATED).visibleRoutes)
    }

    @Test fun nameIsCaseInsensitiveUnicodeOrderWithStableTies() {
        val upper = row("b", "ALPHA", 1, 3)
        val lower = row("a", "alpha", 1, 2)
        val lake = row("c", "湖", 1, 1)
        val mountain = row("d", "山", 1, 1)
        val state = PersonalRouteUiState(routes = listOf(lake, upper, lower, mountain), sort = PersonalRouteSort.NAME)
        assertEquals(listOf(upper, lower, mountain, lake), state.visibleRoutes)
    }

    @Test fun searchAndRefreshKeepSortSelectionAndActualRouteIdentity() {
        val selected = row("a", "Hidden", 1, 3)
        val old = row("b", "山线 B", 2, 2)
        val recent = row("c", "山线 A", 3, 1)
        val state = PersonalRouteUiState(routes = listOf(selected, old, recent), selected = selected,
            searchQuery = " 山线 ", sort = PersonalRouteSort.RECENTLY_IMPORTED)
        assertEquals(listOf(recent, old), state.visibleRoutes)
        assertSame(selected, state.selected)
        val renamed = old.copy(title = "山线 0", updatedAtMs = 4)
        val refreshed = state.copy(routes = listOf(renamed, selected, recent), sort = PersonalRouteSort.NAME)
        assertEquals(listOf(renamed, recent), refreshed.visibleRoutes)
        assertEquals(old.id, refreshed.visibleRoutes.first().id)
        assertEquals(old.revision, refreshed.visibleRoutes.first().revision)
        assertSame(old.gpxBytes, refreshed.visibleRoutes.first().gpxBytes)
        assertEquals(PersonalRouteSort.NAME, refreshed.copy(routes = listOf(selected, recent)).sort)
        assertEquals(listOf(recent), refreshed.copy(routes = listOf(selected, recent)).visibleRoutes)
        assertEquals(listOf(selected, renamed, recent), refreshed.copy(searchQuery = "").visibleRoutes)
    }
}
