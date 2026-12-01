package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteDuplicatesTest {
    private fun row(id: String, bytes: ByteArray) =
        PersonalRouteRow(id, id, 1, bytes, "a".repeat(64), 1, 1)

    @Test fun differentNamesOriginsAndRevisionsStillIdentifyTheSameOriginalFile() {
        val original = row("local", byteArrayOf(1, 2, 3))
        val community = row("community", original.gpxBytes.copyOf()).copy(
            title = "Different name", revision = 7,
            sourceRouteId = "remote", sourceVersionId = "version",
            sourceSha256 = "b".repeat(64), downloadedAtMs = 4)
        val other = row("other", byteArrayOf(4, 5, 6))
        val rows = listOf(community, other, original)

        assertEquals(setOf("local", "community"), duplicatePersonalRouteIds(rows))
        assertEquals(listOf(community, original), matchingPersonalRouteCopies(rows, byteArrayOf(1, 2, 3)))
        assertSame(original.gpxBytes, rows.last().gpxBytes)
        assertEquals(7L, community.revision)
    }

    @Test fun sameSavedShaAndEvenByteArrayHashCollisionDoNotMatchDifferentBytes() {
        val first = row("first", byteArrayOf(0, 31))
        val second = row("second", byteArrayOf(1, 0))
        assertEquals(first.sha256, second.sha256)
        assertEquals(first.gpxBytes.contentHashCode(), second.gpxBytes.contentHashCode())
        val rows = listOf(first, second)

        assertTrue(duplicatePersonalRouteIds(rows).isEmpty())
        assertEquals(listOf(first), matchingPersonalRouteCopies(rows, first.gpxBytes))
    }

    @Test fun excludingSelfPreservesOrderAndEmptyOrSingleListsHaveNoCopies() {
        val first = row("first", byteArrayOf(1))
        val second = row("second", byteArrayOf(1))
        val third = row("third", byteArrayOf(1))
        assertEquals(listOf(second, third), matchingPersonalRouteCopies(
            listOf(first, second, third), first.gpxBytes, excludingId = first.id))
        assertTrue(matchingPersonalRouteCopies(listOf(first), first.gpxBytes, first.id).isEmpty())
        assertTrue(duplicatePersonalRouteIds(listOf(first)).isEmpty())
        assertTrue(duplicatePersonalRouteIds(emptyList()).isEmpty())
        assertTrue(matchingPersonalRouteCopies(emptyList(), first.gpxBytes).isEmpty())
    }
    @Test fun duplicateFilterUsesTheFullLibraryBeforeSearchSourceAndSort() {
        val local = row("local", byteArrayOf(1)).copy(title = "Hill Z")
        val community = row("community", byteArrayOf(1)).copy(title = "Hill A",
            sourceRouteId = "remote", sourceVersionId = "version", sourceSha256 = "a".repeat(64))
        val unique = row("unique", byteArrayOf(2)).copy(title = "Hill B")
        val state = PersonalRouteUiState(routes = listOf(local, unique, community), selected = unique,
            onlyDuplicateFiles = true, searchQuery = " hILL ", sort = PersonalRouteSort.NAME)
        assertEquals(listOf(community, local), state.visibleRoutes)
        assertEquals(listOf(local), state.copy(sourceFilter = PersonalRouteSourceFilter.LOCAL_GPX).visibleRoutes)
        assertSame(unique, state.selected)
        assertEquals(listOf(community, unique, local), state.copy(onlyDuplicateFiles = false).visibleRoutes)
        assertTrue(state.copy(routes = listOf(local, unique)).visibleRoutes.isEmpty())
    }

    @Test fun mixedContentGroupsWithTheSameArrayHashKeepOnlyIndependentExactCopies() {
        val a = byteArrayOf(0, 62)
        val b = byteArrayOf(1, 31)
        val c = byteArrayOf(2, 0)
        assertEquals(a.contentHashCode(), b.contentHashCode())
        assertEquals(a.contentHashCode(), c.contentHashCode())
        val rows = listOf(row("a1", a), row("b1", b), row("c1", c), row("a2", a.copyOf()),
            row("a1", a.copyOf()), row("a3", a.copyOf()), row("c2", c.copyOf()))
        assertEquals(setOf("a1", "a2", "a3", "c1", "c2"), duplicatePersonalRouteIds(rows))
        assertTrue(duplicatePersonalRouteIds(listOf(row("same-id", a), row("same-id", a.copyOf()))).isEmpty())
    }

    @Test fun precomputedDuplicateIdsSupportQuerySourceAndSortWithoutShrinkingTheLibrary() {
        val z = row("z", byteArrayOf(1)).copy(title = "Hill Z")
        val a = row("a", byteArrayOf(1)).copy(title = "Hill A")
        val b = row("b", byteArrayOf(1)).copy(title = "Hill B", sourceRouteId = "remote",
            sourceVersionId = "version", sourceSha256 = "a".repeat(64))
        val unique = row("unique", byteArrayOf(2)).copy(title = "Other")
        val rows = listOf(z, unique, b, a)
        val ids = duplicatePersonalRouteIds(rows)
        val state = PersonalRouteUiState(routes = rows, selected = unique, onlyDuplicateFiles = true,
            sourceFilter = PersonalRouteSourceFilter.LOCAL_GPX, searchQuery = " hILL ", sort = PersonalRouteSort.NAME,
            backupSelectedIds = setOf(b.id))
        assertEquals(listOf(a, z), state.matchingRoutes(ids))
        assertEquals(listOf(b), state.copy(sourceFilter = PersonalRouteSourceFilter.ALL, searchQuery = "Hill B").matchingRoutes(ids))
        assertEquals(listOf(a, b, z), state.copy(sourceFilter = PersonalRouteSourceFilter.ALL).matchingRoutes(ids))
        assertSame(rows, state.routes)
        assertSame(unique, state.selected)
        assertEquals(setOf(b.id), state.backupSelectedIds)
        val refreshed = state.copy(routes = listOf(a, unique))
        assertTrue(refreshed.matchingRoutes(duplicatePersonalRouteIds(refreshed.routes)).isEmpty())
    }

}
