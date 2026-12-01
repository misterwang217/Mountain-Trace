package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalRouteRow
import org.junit.Assert.*
import org.junit.Test

class PersonalRouteDeletionTest {
    private fun row(id: String, title: String) = PersonalRouteRow(id, title, 1, byteArrayOf(1, 2), "hash", 1, 1)

    @Test fun confirmationKeepsOriginalTargetAcrossSearchSortAndArrayCopies() {
        val a = row("a", "Alpha"); val b = row("b", "Beta")
        val target = PersonalRouteDeletion(a)
        val state = PersonalRouteUiState(routes = listOf(b, a), searchQuery = "Beta", sort = PersonalRouteSort.NAME)
        assertEquals(listOf(b), state.visibleRoutes)
        assertTrue(target.isPresent(state.routes))
        assertEquals("a", target.expected.id)
        assertTrue(target.isPresent(listOf(a.copy(gpxBytes = a.gpxBytes.copyOf()))))
        a.gpxBytes[0] = 9
        assertArrayEquals(byteArrayOf(1, 2), target.expected.gpxBytes)
        assertFalse(target.isPresent(listOf(a)))
    }

    @Test fun metadataContentRevisionAndDeletionInvalidateConfirmation() {
        val a = row("a", "Alpha"); val target = PersonalRouteDeletion(a)
        for (changed in listOf(a.copy(title = "Renamed"), a.copy(updatedAtMs = 2),
            a.copy(revision = 2), a.copy(sourceVersionId = "v2"), a.copy(gpxBytes = byteArrayOf(1, 3)))) {
            assertFalse(target.isPresent(listOf(changed)))
        }
        assertFalse(target.isPresent(emptyList()))
        assertFalse(target.isPresent(listOf(row("b", "Alpha"))))
    }
}
