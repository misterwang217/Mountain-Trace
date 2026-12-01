package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteSourceFilterTest {
    private val hash = "a".repeat(64)
    private fun row(id: String, title: String) = PersonalRouteRow(id, title, 1, byteArrayOf(1), hash, 1, 1)
    private fun community(id: String, title: String) = row(id, title).copy(
        sourceRouteId = "remote", sourceVersionId = id, sourceSha256 = hash, downloadedAtMs = 2)

    @Test fun savedOriginKeepsLocallyEditedCommunityAndSeparatesUnknownWithoutChangingRows() {
        val local = row("l", "Local")
        val original = community("o", "Original")
        val edited = community("e", "Edited").copy(revision = 5, sha256 = "b".repeat(64))
        val partial = row("p", "Partial").copy(sourceVersionId = "version")
        val invalid = community("i", "Invalid").copy(sourceSha256 = "bad")
        val blank = community("b", "Blank").copy(sourceRouteId = " ")
        val rows = listOf(local, edited, partial, original, invalid, blank)
        val state = PersonalRouteUiState(routes = rows)
        assertSame(rows, state.visibleRoutes)
        assertEquals(listOf(local), state.copy(sourceFilter = PersonalRouteSourceFilter.LOCAL_GPX).visibleRoutes)
        assertEquals(listOf(edited, original), state.copy(sourceFilter = PersonalRouteSourceFilter.COMMUNITY).visibleRoutes)
        assertEquals(listOf(partial, invalid, blank), state.copy(sourceFilter = PersonalRouteSourceFilter.UNKNOWN).visibleRoutes)
        assertSame(rows, state.routes)
        assertEquals(5L, edited.revision)
        assertEquals(hash, edited.sourceSha256)
    }

    @Test fun filterCombinesWithQueryAndSortKeepsHiddenSelectionAndRefreshChoices() {
        val local = row("l", "Hill A")
        val z = community("z", "Hill Z")
        val a = community("a", "Hill B")
        val routes = listOf(z, local, a)
        val state = PersonalRouteUiState(routes = routes, selected = local, searchQuery = " hILL ",
            sourceFilter = PersonalRouteSourceFilter.COMMUNITY, sort = PersonalRouteSort.NAME)
        assertEquals(listOf(a, z), state.visibleRoutes)
        assertSame(local, state.selected)
        assertEquals(listOf(local, a, z), state.copy(sourceFilter = PersonalRouteSourceFilter.ALL).visibleRoutes)
        assertTrue(state.copy(searchQuery = "missing").visibleRoutes.isEmpty())
        val renamed = z.copy(title = "Other")
        val refreshed = state.copy(routes = listOf(renamed, local, a))
        assertEquals(listOf(a), refreshed.visibleRoutes)
        assertEquals(PersonalRouteSourceFilter.COMMUNITY, refreshed.sourceFilter)
        assertEquals(PersonalRouteSort.NAME, refreshed.sort)
        assertEquals(" hILL ", refreshed.searchQuery)
        assertSame(local, refreshed.selected)
        assertSame(a.gpxBytes, refreshed.visibleRoutes.single().gpxBytes)
        assertSame(routes, state.routes)
    }
}
