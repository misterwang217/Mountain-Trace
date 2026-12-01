package com.example.shanji.dev.ui

import android.content.Intent
import com.example.shanji.dev.data.*
import com.example.shanji.dev.domain.track.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ActivitySummaryTextTest {
    @Test fun defaultOmitsNotesAndPrivateMetadataAndOriginalFileName() {
        val text = activitySummaryText(saved())
        assertTrue(text.startsWith("导入的徒步活动\n"))
        assertTrue(text.contains("2026-10-01"))
        assertTrue(text.contains("来自已保存档案，不包含轨迹文件或照片。"))
        listOf("private-notes", "private-id", "private-file.gpx", "tracks/private.gpx", "private-hash",
            "private-content", "private-parameters").forEach { assertFalse(text.contains(it)) }
    }

    @Test fun explicitNotesUsesSavedTitleAndNotesAndOmitsBlankNotes() {
        val item = saved()
        val titled = item.copy(activity = item.activity.copy(title = "已保存标题"))
        assertTrue(activitySummaryText(titled, true).startsWith("已保存标题\n"))
        assertTrue(activitySummaryText(titled, true).contains("备注：\nprivate-notes"))
        assertFalse(activitySummaryText(titled.copy(activity = titled.activity.copy(notes = "  ")), true).contains("备注："))
        assertTrue(activitySummaryText(item.copy(activity = item.activity.copy(origin = "gps_recording")))
            .startsWith("手机记录的徒步活动"))
    }

    @Test fun missingZeroAndPartialRemainDistinct() {
        val text = activitySummaryText(saved(metrics = mapOf(
            "distance" to Metric.known(0.0, "m"),
            "elevation_gain" to Metric.known(10.0, "m", 0.5, "partial"),
            "total_time" to Metric.missing("s", "source_missing", "private-missing-detail"),
        )))
        assertTrue(text.contains("距离：0.0 m"))
        assertTrue(text.contains("累计爬升：10.0 m（仅有效样本）"))
        assertTrue(text.contains("总时长：未知（源数据缺失）"))
        assertTrue(text.contains("移动时长：未知"))
        assertFalse(text.contains("private-missing-detail"))
    }

    @Test fun failedAndUnavailableSummaryNeverPublishTheirNumbers() {
        listOf(SummaryStatus.CALCULATION_FAILED, SummaryStatus.UNAVAILABLE).forEach { status ->
            val text = activitySummaryText(saved(status = status))
            assertTrue(text.contains("距离：未知"))
            assertFalse(text.contains("1000.0"))
        }
    }

    @Test fun invalidUnitsAndNegativeMetricsAreUnknown() {
        val text = activitySummaryText(saved(metrics = mapOf(
            "distance" to Metric.known(1.0, "km"),
            "elevation_gain" to Metric.known(-1.0, "m"),
            "total_time" to Metric.known(1.0, "m"),
            "moving_time" to Metric.known(-60.0, "s"),
        )))
        listOf("距离", "累计爬升", "总时长", "移动时长").forEach { assertTrue(text.contains("$it：未知")) }
    }

    @Test fun unavailableOriginalStillAllowsSavedHistorySummary() {
        listOf("missing", "corrupt").forEach { state ->
            val text = activitySummaryText(saved(assetState = state))
            assertTrue(text.contains("已保存历史摘要；原件不可用。"))
            assertTrue(text.contains("距离：1000.0 m"))
        }
    }

    @Test fun shareIntentContainsOnlyPlainTextAndNoUriGrants() {
        val intent = activitySummaryShareIntent("synthetic summary")
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals("synthetic summary", intent.getStringExtra(Intent.EXTRA_TEXT))
        assertFalse(intent.hasExtra(Intent.EXTRA_STREAM))
        assertNull(intent.clipData)
        assertNull(intent.data)
        assertEquals(0, intent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        assertEquals(setOf(Intent.EXTRA_TEXT), intent.extras!!.keySet())
    }

    private fun saved(
        metrics: Map<String, Metric> = mapOf("distance" to Metric.known(1000.0, "m")),
        status: SummaryStatus = SummaryStatus.PARTIAL,
        assetState: String = "ready",
    ): SavedActivity {
        val activity = ActivityRow("private-id", "private-asset", "private-summary", "2026-10-01",
            "source_time", "date", null, null, null, 0, 0, notes = "private-notes")
        val asset = AssetRow("private-asset", "private-content", "tracks/private.gpx", "private-hash", 1,
            "private-file.gpx", 0, 0, state = assetState)
        val summary = TrackSummary("private-hash", "parser", "contract", "private-parameters", "private-hash",
            status, metrics, 1, 1, 1, 0.0, 0.0, emptySet())
        return SavedActivity(activity, asset, summary)
    }
}
