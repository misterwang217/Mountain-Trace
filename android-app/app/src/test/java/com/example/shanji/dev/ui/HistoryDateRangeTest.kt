package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class HistoryDateRangeTest {
    @Test fun crossMonthIncludesBothBoundaryDaysAndRejectsUnknownDates() {
        val range = parseHistoryDateRange("2026-09-30", "2026-10-08")
        assertFalse(range.contains("2026-09-29"))
        assertTrue(range.contains("2026-09-30"))
        assertTrue(range.contains("2026-10-01"))
        assertTrue(range.contains("2026-10-08"))
        assertFalse(range.contains("2026-10-09"))
        assertFalse(range.contains(null))
        assertFalse(range.contains("unknown"))
        assertFalse(range.contains("2026-02-30"))
    }

    @Test fun openEndsAndClearingPreserveUnknownDateActivitiesWhenNoRangeIsApplied() {
        assertTrue(parseHistoryDateRange("", "2026-10-08").contains("2025-01-01"))
        assertFalse(parseHistoryDateRange("", "2026-10-08").contains("2026-10-09"))
        assertTrue(parseHistoryDateRange("2026-10-08", "").contains("2027-01-01"))
        assertFalse(parseHistoryDateRange("2026-10-08", "").contains("2026-10-07"))
        val cleared = parseHistoryDateRange(" \t", "")
        assertFalse(cleared.active)
        assertTrue(cleared.contains(null))
        assertTrue(cleared.contains("invalid saved date"))
    }

    @Test fun impossibleDatesAndReversedRangeCannotBecomeAppliedFilters() {
        for ((start, end) in listOf("2026-02-29" to "", "2026-13-01" to "",
            "2026-1-01" to "", "0000-01-01" to "", "2026-10-09" to "2026-10-08",
            "" to "2026-04-31")) {
            try { parseHistoryDateRange(start, end); fail("Invalid range must be rejected") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun leapDaySingleDayAndWhitespaceAreHandledAsSavedCalendarDates() {
        val range = parseHistoryDateRange(" 2024-02-29 ", "2024-02-29")
        assertTrue(range.contains("2024-02-29"))
        assertFalse(range.contains("2024-02-28"))
        assertFalse(range.contains("2024-03-01"))
    }
}
