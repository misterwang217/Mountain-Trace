package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteSearchTest {
    private fun row(id: String, title: String) = PersonalRouteRow(id, title, 1,
        byteArrayOf(1, 2), "synthetic", 1, 1)

    @Test fun matchingUsesTrimmedCaseInsensitiveTitleSubstringAndKeepsOrder() {
        val a = row("a", "黄山 West Loop")
        val b = row("b", "West Lake")
        val c = row("c", "黄山东线")
        val state = PersonalRouteUiState(routes = listOf(c, a, b), searchQuery = "  wEsT  ")
        assertEquals(listOf(a, b), state.visibleRoutes)
        assertEquals(listOf(c, a), state.copy(searchQuery = "黄山").visibleRoutes)
        assertEquals(emptyList<PersonalRouteRow>(), state.copy(searchQuery = "west loop extra").visibleRoutes)
        assertEquals(listOf(c, a, b), state.routes)
    }

    @Test fun clearingSearchRestoresAllAndHiddenSelectionIsUnchanged() {
        val a = row("a", "Alpha")
        val b = row("b", "Beta")
        val routes = listOf(a, b)
        val state = PersonalRouteUiState(routes = routes, selected = b, searchQuery = "Alpha")
        assertEquals(listOf(a), state.visibleRoutes)
        assertSame(b, state.selected)
        assertSame(routes, state.copy(searchQuery = "").visibleRoutes)
        assertSame(routes, state.copy(searchQuery = "  ").visibleRoutes)
        assertSame(b, state.copy(searchQuery = "missing").selected)
        assertEquals(2, state.routes.size)
    }

    @Test fun refreshedRenameAndDeletionReevaluateCurrentQueryWithoutChangingIdentity() {
        val original = row("a", "Old name")
        val state = PersonalRouteUiState(routes = listOf(original), selected = original, searchQuery = "new")
        assertTrue(state.visibleRoutes.isEmpty())
        val renamed = original.copy(title = "New name", updatedAtMs = 2)
        val refreshed = state.copy(routes = listOf(renamed), selected = renamed)
        assertEquals(listOf(renamed), refreshed.visibleRoutes)
        assertEquals(original.id, refreshed.visibleRoutes.single().id)
        assertEquals(original.revision, refreshed.visibleRoutes.single().revision)
        assertSame(original.gpxBytes, refreshed.visibleRoutes.single().gpxBytes)
        assertTrue(refreshed.copy(routes = emptyList()).visibleRoutes.isEmpty())
        assertEquals("new", refreshed.copy(routes = emptyList()).searchQuery)
    }
}
