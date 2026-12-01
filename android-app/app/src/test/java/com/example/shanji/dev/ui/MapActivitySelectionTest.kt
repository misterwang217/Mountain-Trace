package com.example.shanji.dev.ui

import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import org.junit.Assert.*
import org.junit.Test

class MapActivitySelectionTest {
    private fun saved(
        id: String,
        title: String? = null,
        originalName: String? = null,
        origin: String = "gpx_import",
        notes: String? = null,
        state: String = "ready",
    ) = SavedActivity(
        ActivityRow(id, "asset-$id", "summary-$id", "2026-10-10", "source_time", "date", null,
            null, null, 0, 0, title = title, notes = notes, origin = origin),
        AssetRow("asset-$id", "content-$id", "not-an-existing-file/$id.gpx", "0".repeat(64), 1,
            originalName, 0, 0, state = state),
        TrackSummary("0".repeat(64), "parser", "contract", "{}", "hash", SummaryStatus.PARTIAL,
            emptyMap(), 1, 1, 1, 0.0, 0.0, emptySet()),
    )
    private fun ids(items: List<SavedActivity>) = items.map { it.activity.id }

    @Test fun emptyInputAndBlankQueryKeepAllSavedMetadataInOriginalOrder() {
        for (source in ActivitySourceFilter.entries) {
            assertTrue(mapActivityChoices(emptyList(), "山", source).isEmpty())
        }
        val items = listOf(saved("z", origin = "gps_recording"), saved("a"), saved("unknown", origin = "legacy"))
        for (query in listOf("", " ", "\t\n")) {
            val result = mapActivityChoices(items, query, ActivitySourceFilter.ALL)
            assertEquals(listOf("z", "a", "unknown"), ids(result))
            items.indices.forEach { assertSame(items[it], result[it]) }
        }
    }
    @Test fun chineseRouteNameAndEnglishCaseInsensitiveQueryFindExpectedSavedRoutes() {
        val items = listOf(saved("gym", title = "体育馆北侧小道"), saved("ridge", title = "Ridge HIKE"),
            saved("lake", title = "湖边散步"))
        assertEquals(listOf("gym"), ids(mapActivityChoices(items, "  北侧  ", ActivitySourceFilter.ALL)))
        assertEquals(listOf("ridge"), ids(mapActivityChoices(items, "hike", ActivitySourceFilter.ALL)))
        assertTrue(mapActivityChoices(items, "山顶", ActivitySourceFilter.ALL).isEmpty())
    }
    @Test fun renamedActivityCanBeFoundByItsSavedTitleAndOriginalFilename() {
        val renamed = saved("renamed", title = "周末内环", originalName = "Campus-Route.GPX")
        val items = listOf(renamed, saved("other", title = "另一条小道"))
        for (query in listOf("内环", "campus-route.gpx")) {
            val result = mapActivityChoices(items, query, ActivitySourceFilter.ALL)
            assertEquals(listOf("renamed"), ids(result))
            assertSame(renamed, result.single())
        }
        assertEquals("Campus-Route.GPX", renamed.asset.originalName)
        assertEquals("周末内环", renamed.activity.title)
    }
    @Test fun missingTitleOrFilenameDoesNotCreateFalseMatchesOrHideOtherField() {
        val items = listOf(saved("title", title = "海珠小道"), saved("file", originalName = "海珠.gpx"),
            saved("neither"))
        assertEquals(listOf("title", "file"), ids(mapActivityChoices(items, "海珠", ActivitySourceFilter.ALL)))
        assertTrue(mapActivityChoices(items, "null", ActivitySourceFilter.ALL).isEmpty())
    }
    @Test fun phoneAndImportSourcesAreSeparatedEvenForIdenticalNames() {
        val items = listOf(saved("import", title = "田径场"),
            saved("phone", title = "田径场", origin = "gps_recording"),
            saved("future", title = "田径场", origin = "future_source"))
        assertEquals(listOf("phone"), ids(mapActivityChoices(items, "", ActivitySourceFilter.PHONE)))
        assertEquals(listOf("import"), ids(mapActivityChoices(items, "", ActivitySourceFilter.GPX_IMPORT)))
        assertEquals(listOf("import", "phone", "future"), ids(mapActivityChoices(items, "", ActivitySourceFilter.ALL)))
    }
    @Test fun queryAndSourceMustBothMatchWithoutReorderingMatches() {
        val items = listOf(saved("phone-first", title = "Campus WEST", origin = "gps_recording"),
            saved("import", originalName = "Campus.GPX"),
            saved("phone-other", title = "Lake", origin = "gps_recording"),
            saved("phone-last", originalName = "campus-east.gpx", origin = "gps_recording"))
        assertEquals(listOf("phone-first", "phone-last"),
            ids(mapActivityChoices(items, "CAMPUS", ActivitySourceFilter.PHONE)))
        assertEquals(listOf("import"), ids(mapActivityChoices(items, "campus", ActivitySourceFilter.GPX_IMPORT)))
        assertTrue(mapActivityChoices(items, "Lake", ActivitySourceFilter.GPX_IMPORT).isEmpty())
    }
    @Test fun equalDisplayNamesKeepDistinctCompleteIdentitiesAndOriginalObjects() {
        val first = saved("01234567-1111-4444-aaaa-000000000001", title = "同名路线", originalName = "same.gpx")
        val second = saved("01234567-1111-4444-aaaa-000000000002", title = "同名路线", originalName = "same.gpx")
        val result = mapActivityChoices(listOf(second, first), "同名", ActivitySourceFilter.ALL)
        assertEquals(listOf(second.activity.id, first.activity.id), ids(result))
        assertSame(second, result[0])
        assertSame(first, result[1])
        assertNotEquals(result[0].activity.id, result[1].activity.id)
    }
    @Test fun searchingAndChangingSourceDoesNotAlterInputOrSavedMetadata() {
        val items = mutableListOf(saved("b", title = "Gym", notes = "私人备注"),
            saved("a", title = "GYM", origin = "gps_recording"), saved("c", title = "Lake"))
        val snapshot = items.toList()
        mapActivityChoices(items, "gym", ActivitySourceFilter.PHONE)
        mapActivityChoices(items, "absent", ActivitySourceFilter.GPX_IMPORT)
        assertEquals(snapshot, items)
        items.indices.forEach { assertSame(snapshot[it], items[it]) }
        assertEquals("私人备注", items.first().activity.notes)
    }
    @Test fun pickerSearchDoesNotExposeNotesIdsOrDatesAsSearchFields() {
        val item = saved("secret-id", title = "Gym", originalName = "walk.gpx", notes = "内环补水")
        for (query in listOf("内环补水", "secret-id", "2026-10-10")) {
            assertTrue(mapActivityChoices(listOf(item), query, ActivitySourceFilter.ALL).isEmpty())
        }
        assertEquals(listOf(item), mapActivityChoices(listOf(item), "walk", ActivitySourceFilter.ALL))
    }
    @Test fun missingAndCorruptAssetsRemainChoicesWithoutAttemptingFileReads() {
        val items = listOf(saved("missing", originalName = "Campus.gpx", state = "missing"),
            saved("corrupt", title = "Campus trail", state = "corrupt"))
        assertEquals(items, mapActivityChoices(items, "campus", ActivitySourceFilter.GPX_IMPORT))
    }
    @Test fun searchUsesLiteralTextRatherThanPatternExpansion() {
        val items = listOf(saved("literal", title = "小道[北].*"), saved("plain", title = "小道北侧"))
        assertEquals(listOf("literal"), ids(mapActivityChoices(items, "[北].*", ActivitySourceFilter.ALL)))
        assertEquals(listOf("literal"), ids(mapActivityChoices(items, ".*", ActivitySourceFilter.ALL)))
    }
}
