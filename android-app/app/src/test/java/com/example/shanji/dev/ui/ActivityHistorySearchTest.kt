package com.example.shanji.dev.ui

import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import java.time.YearMonth
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ActivityHistorySearchTest {
    @Test fun savedNotesAreSearchableAlongsideTitleAndOriginalName() {
        val saved = item("a", "2026-10-04", "gps_recording", "向西走内环，途中补水")
        for (query in listOf("标题", "route.GPX", "内环", "  补水  ")) {
            assertEquals(listOf(saved), filterActivities(listOf(saved), query, ActivitySourceFilter.ALL))
        }
        assertTrue(filterActivities(listOf(saved), "不存在", ActivitySourceFilter.ALL).isEmpty())
    }

    @Test fun noteSearchStillCombinesMonthSourceAndExistingSort() {
        val a = item("a", "2026-10-01", "gps_recording", "补水")
        val b = item("b", "2026-10-04", "gps_recording", "补水")
        val c = item("c", "2026-09-01", "gps_recording", "补水")
        val d = item("d", "2026-10-04", "gpx_import", "补水")
        val records = listOf(a, b, c, d)
        val snapshot = records.toList()
        val result = sortActivities(filterActivities(records, "补水", ActivitySourceFilter.PHONE,
            YearMonth.of(2026, 10)), ActivityHistorySort.DATE_NEWEST)
        assertEquals(listOf(b, a), result)
        assertEquals(snapshot, records)
    }

    @Test fun missingAssetDoesNotHideSearchableSavedNotes() {
        val saved = item("a", "2026-10-04", "gpx_import", "原件待找回").let {
            it.copy(asset = it.asset.copy(state = "missing"))
        }
        assertEquals(listOf(saved), filterActivities(listOf(saved), "找回", ActivitySourceFilter.ALL))
    }

    @Test fun nullAndBlankQueriesKeepExistingHistoryWithoutSpuriousExcerpts() {
        assertTrue(historySearchMatches(" \t ", null, null))
        assertFalse(historySearchMatches("备注", null, null))
        assertNull(historyNotesExcerpt(null, "备注"))
        assertNull(historyNotesExcerpt("补水", "  "))
        assertNull(historyNotesExcerpt("补水", "内环"))
        assertEquals("补水", historyNotesExcerpt("补水", "补水"))
    }

    @Test fun searchIsLiteralAndIndependentOfDefaultLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertTrue(historySearchMatches("HIKE", "hike notes"))
            assertEquals("hike notes", historyNotesExcerpt("hike notes", "HIKE"))
            assertTrue(historySearchMatches("[内环].*", "记录[内环].*"))
            assertFalse(historySearchMatches(".*", "内环"))
        } finally { Locale.setDefault(previous) }
    }

    @Test fun longNoteShowsBoundedContextAroundHitInsteadOfOnlyItsBeginning() {
        val notes = "前".repeat(1_000) + "内环补水\n\t安全返回" + "后".repeat(1_000)
        val excerpt = checkNotNull(historyNotesExcerpt(notes, "内环补水"))
        assertTrue(excerpt.contains("内环补水 安全返回"))
        assertTrue(excerpt.startsWith("…") && excerpt.endsWith("…"))
        assertTrue(excerpt.length <= 122)
        assertFalse(excerpt.contains('\n') || excerpt.contains('\t'))
    }

    @Test fun truncationDoesNotSplitEmojiSurrogatePairs() {
        val notes = "🥾".repeat(30) + "山顶" + "🥾".repeat(100)
        val excerpt = checkNotNull(historyNotesExcerpt(notes, "山顶"))
        assertTrue(excerpt.contains("山顶"))
        assertTrue(excerpt.length <= 122)
        excerpt.forEachIndexed { index, ch ->
            if (ch.isHighSurrogate()) assertTrue(index + 1 < excerpt.length && excerpt[index + 1].isLowSurrogate())
            if (ch.isLowSurrogate()) assertTrue(index > 0 && excerpt[index - 1].isHighSurrogate())
        }
    }

    @Test fun excerptCollapsesUnicodeLineSeparatorsAndSpacesWithoutChangingSearchText() {
        val notes = "内环\u2028补水\u2029返回\u00a0\u2009休息"
        assertEquals("内环 补水 返回 休息", historyNotesExcerpt(notes, "补水"))
        assertTrue(historySearchMatches("内环\u2028补水", notes))
        assertFalse(historySearchMatches("内环 补水", notes)) // Search remains a literal saved-text match.
    }

    private fun item(id: String, date: String, origin: String, notes: String?) = SavedActivity(
        ActivityRow(id, "asset", "summary", date, "source_time", "date", null, null, null, 0, 0,
            title = "活动标题", notes = notes, origin = origin),
        AssetRow("asset", "content", "tracks/a.gpx", "0".repeat(64), 1, "route.gpx", 0, 0),
        TrackSummary("0".repeat(64), "parser", "contract", "{}", "hash", SummaryStatus.PARTIAL,
            mapOf("distance" to Metric.known(1_000.0, "m")), 1, 1, 1, 0.0, 0.0, emptySet()),
    )
}
