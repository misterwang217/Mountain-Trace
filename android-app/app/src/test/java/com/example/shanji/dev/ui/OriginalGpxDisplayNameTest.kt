package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class OriginalGpxDisplayNameTest {
    @Test fun savedTitleAndArchiveDateTakePriorityOverOriginalName() {
        assertEquals("2026-10-04-33栋内环.gpx", originalGpxDisplayName(" 33栋内环 ", "walk.gpx", "2026-10-04"))
    }
    @Test fun untitledImportUsesLeafNameWithExactlyOneGpxExtension() {
        assertEquals("2026-10-04-Route.gpx", originalGpxDisplayName(null, "C:\\tracks/Route.GPX.gpx", "2026-10-04"))
        assertEquals("2026-10-04-徒步活动.gpx", originalGpxDisplayName(" ", null, "2026-10-04"))
    }
    @Test fun invalidDatesCannotInventAnActivityDateOrEnterThePath() {
        listOf("2026-02-29", "../today", "", "+10000-01-01").forEach {
            assertEquals("shanji-内环.gpx", originalGpxDisplayName("内环", null, it))
        }
        assertEquals("2024-02-29-内环.gpx", originalGpxDisplayName("内环", null, "2024-02-29"))
    }
    @Test fun pathControlAndDirectionCharactersAreNeutralized() {
        val bidi = "\u061c\u200e\u200f\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069"
        val name = originalGpxDisplayName("../a\\b:c*?\"<>|\n$bidi", null, "2026-10-04")
        assertTrue(name.startsWith("2026-10-04-"))
        assertFalse(name.any { Character.isISOControl(it) || it in "\\/:*?\"<>|" || it in bidi })
        assertTrue(name.endsWith(".gpx"))
        assertEquals("shanji-CON.gpx", originalGpxDisplayName("CON", null, "unknown"))
    }
    @Test fun emptyOrDotOnlyStemHasReadableFallback() {
        listOf("...", ".gpx", ".GPX.gpx").forEach {
            assertEquals("2026-10-04-徒步活动.gpx", originalGpxDisplayName(it, null, "2026-10-04"))
        }
    }
    @Test fun longUnicodeNamesRemainBoundedWithoutSplittingEmoji() {
        val name = originalGpxDisplayName("字".repeat(59) + "🥾" + "山".repeat(200), null, "2026-10-04")
        assertEquals("2026-10-04-" + "字".repeat(59) + ".gpx", name)
        assertTrue(name.toByteArray(Charsets.UTF_8).size < 255)
    }
    @Test fun sameMetadataProducesStableSuggestionWithoutChangingSourceStrings() {
        val title = "内环.GPX"
        assertEquals("2026-10-04-内环.gpx", originalGpxDisplayName(title, "source.gpx", "2026-10-04"))
        assertEquals("内环.GPX", title)
    }
}
