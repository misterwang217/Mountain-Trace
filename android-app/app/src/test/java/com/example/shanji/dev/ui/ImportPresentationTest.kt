package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PhotoAttachmentException
import com.example.shanji.dev.data.PersonalArchiveExportException
import com.example.shanji.dev.data.PersonalArchiveRestoreException
import com.example.shanji.dev.data.PersonalArchiveRestorePreview
import com.example.shanji.dev.data.PersonalArchiveRestoreReport
import com.example.shanji.dev.data.SavedTrackLoadResult
import com.example.shanji.dev.domain.track.NormalizedTrackPoint
import com.example.shanji.dev.domain.track.TrackOutline
import com.example.shanji.dev.domain.track.TrackOutlineSegment
import com.example.shanji.dev.domain.track.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest

class ImportPresentationTest {
    @Test fun unconfirmedStartupDoesNotClaimAnIndependentPointWasDrawn() {
        val outline = TrackOutline(emptyList(), 1, 0, sourceSegmentCount = 1, recoveryUnconfirmedPointCount = 1)
        assertTrue(trackOutlineCaption(outline).contains("暂不绘图"))
        assertTrue(savedTrackSketchCaption(outline).contains("原点已保存"))
        assertFalse(trackOutlineCaption(outline).contains("已显示为独立点"))
    }

    @Test fun missingRecoverySourceExplainsOriginalGpxFallback() {
        assertEquals("", recoveryUnavailableCaption(false))
        assertTrue(recoveryUnavailableCaption(true).contains("显示原GPX"))
        assertTrue(recoveryUnavailableCaption(true).contains("原件和统计保持"))
    }

    @Test fun recoveryCaptionDistinguishesSavedPointsFromDrawingConfidence() {
        assertEquals("", recoveryDisplayCaption(0))
        val copy = recoveryDisplayCaption(3)
        assertTrue(copy.contains("3 个起步、恢复或突跳位置"))
        assertTrue(copy.contains("暂不用于绘图"))
        assertTrue(copy.contains("原点已保存"))
        assertTrue(copy.contains("原统计保持"))
    }

    @Test fun outlineCaptionExplainsGapsEvenWhenOnlySingletonsRemain() {
        val outline = TrackOutline(listOf(
            com.example.shanji.dev.domain.track.TrackOutlineSegment(listOf(
                com.example.shanji.dev.domain.track.NormalizedTrackPoint(0.5f, 0.5f))),
            com.example.shanji.dev.domain.track.TrackOutlineSegment(listOf(
                com.example.shanji.dev.domain.track.NormalizedTrackPoint(0.6f, 0.5f)))),
            2, 2, sourceSegmentCount = 1, discontinuityCount = 1)
        assertTrue(trackOutlineCaption(outline).contains("1 处采样间断"))
        assertTrue(trackOutlineCaption(outline).contains("两端不连线"))
        assertTrue(trackOutlineCaption(outline).contains("原轨迹和统计保持"))
    }

    @Test fun unknownMetricsNeverLookLikeZero() {
        assertEquals("未知（源数据缺失）", metricText(Metric.missing("s", "incomplete_source", "missing")))
        assertEquals("0.0 分钟", metricText(Metric.known(0.0, "s")))
        assertEquals("3.60 km/h", metricText(Metric.known(1.0, "m/s")))
        assertTrue(metricText(Metric.known(10.0, "m", 0.5, "partial")).contains("仅有效样本"))
    }
    @Test fun errorsDoNotExposeProviderUrisOrPrivatePaths() {
        assertFalse(importErrorMessage(SecurityException("content://private/path")).contains("content:"))
        assertTrue(importErrorMessage(GpxException(GpxErrorCode.INVALID_COORDINATE)).contains("无效坐标"))
        assertTrue(assetStateLabel("missing").contains("已保留"))
    }
    @Test fun photoFailuresAreRecoverableAndNeverExposePrivateDetails() {
        assertTrue(photoAttachmentErrorMessage(PhotoAttachmentException("PHOTO_TOO_LARGE")).contains("20 MiB"))
        assertTrue(photoAttachmentErrorMessage(PhotoAttachmentException("UNSUPPORTED_MIME_TYPE")).contains("JPEG、PNG 或 WebP"))
        assertFalse(photoAttachmentErrorMessage(SecurityException("content://private/photo")).contains("content:"))
    }
    @Test fun personalArchiveRestorePreviewAndOutcomesExplainAdditiveBehavior() {
        assertTrue(PERSONAL_ARCHIVE_EXPORT_DISCLAIMER.contains("个人徒步轨迹与照片"))
        assertTrue(PERSONAL_ARCHIVE_EXPORT_DISCLAIMER.contains("妥善保管"))
        assertTrue(PERSONAL_ARCHIVE_EXPORT_DISCLAIMER.contains("不覆盖已有活动"))
        assertTrue(PERSONAL_ARCHIVE_EXPORT_DISCLAIMER.contains("完整校验"))
        val failedSource = personalArchivePreparationErrorMessage(
            PersonalArchiveExportException("TRACK_MISSING", activityId = "private-activity-id"),
        )
        assertTrue(failedSource.contains("未生成档案包"))
        assertTrue(failedSource.contains("原有活动与照片未被修改"))
        assertFalse(failedSource.contains("private-activity-id"))
        val failedCopy = personalArchiveCopyFailureMessage(temporaryFileCleaned = true)
        assertTrue(failedCopy.contains("目标文件可能不完整"))
        assertTrue(failedCopy.contains("不要将其作为备份使用"))
        val success = personalArchiveSuccessMessage(temporaryFileCleaned = true)
        assertTrue(success.contains("个人徒步轨迹与照片"))
        assertTrue(success.contains("追加恢复"))

        val preview = PersonalArchiveRestorePreview("restore-id", 6, 3, 2, 1, 4, 1)
        val message = personalArchiveRestorePreviewMessage(preview)
        assertTrue(message.contains("共 6 项活动"))
        assertTrue(message.contains("新增 3 项活动和 4 张照片"))
        assertTrue(message.contains("跳过已存在 2 项及冲突 1 项"))
        assertTrue(message.contains("现有活动不会被覆盖"))
        val restored = personalArchiveRestoreSuccessMessage(PersonalArchiveRestoreReport(3, 2, 1, 4, 1))
        assertTrue(restored.contains("恢复完成"))
        assertTrue(restored.contains("新增 3 项活动和 4 张照片"))
        assertTrue(restored.contains("跳过已存在 2 项、冲突 1 项"))
        val routesOnly = PersonalArchiveRestorePreview("routes-only", 0, 0, 0, 0, 0, 0,
            routeCount = 3, routesToAdd = 1, existingRoutes = 1, conflictingRoutes = 1, referenceSnapshotsToAdd = 0)
        val routesMessage = personalArchiveRestorePreviewMessage(routesOnly)
        assertTrue(routesMessage.contains("路线共 3 条"))
        assertTrue(routesMessage.contains("冲突 1 条"))
        assertTrue(routesMessage.contains("已有路线不覆盖"))
        val restoredRoutes = personalArchiveRestoreSuccessMessage(PersonalArchiveRestoreReport(0, 0, 0, 0, 0,
            routesAdded = 1, conflictingRoutesSkipped = 1))
        assertTrue(restoredRoutes.contains("路线新增 1 条"))

        assertTrue(personalArchiveRestoreErrorMessage(PersonalArchiveRestoreException("MANIFEST_SHA256_MISMATCH"))
            .contains("无法通过完整性验证"))
        assertTrue(personalArchiveRestoreErrorMessage(PersonalArchiveRestoreException("PREVIEW_STALE"))
            .contains("未执行恢复"))
        assertTrue(personalArchiveRestoreErrorMessage(PersonalArchiveRestoreException("SOURCE_PERMISSION_DENIED"))
            .contains("允许读取"))
        assertTrue(personalArchiveRestoreErrorMessage(SecurityException("content://private/path"))
            .contains("现有活动没有更改"))
        assertFalse(personalArchiveRestoreErrorMessage(SecurityException("content://private/path")).contains("content:"))
    }

    @Test fun archiveCopyVerifiesByteCountAndShaBeforeReportingSuccess() {
        val bytes = "personal archive bytes".toByteArray()
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val output = ByteArrayOutputStream()

        assertEquals(bytes.size.toLong(), copyVerifiedArchive(ByteArrayInputStream(bytes), output, bytes.size.toLong(), sha256))
        assertArrayEquals(bytes, output.toByteArray())
        assertThrows(IOException::class.java) {
            copyVerifiedArchive(ByteArrayInputStream(bytes), ByteArrayOutputStream(), bytes.size.toLong() + 1, sha256)
        }
        assertThrows(IOException::class.java) {
            copyVerifiedArchive(ByteArrayInputStream(bytes), ByteArrayOutputStream(), bytes.size.toLong(), "0".repeat(64))
        }
    }
    @Test fun recordedHistoryUsesRecordedLabels() {
        assertEquals("手机记录的徒步活动", activityName("gps_recording", null))
        assertEquals("导入的徒步活动", activityName("gpx_import", null))
        assertEquals("秋日环线", activityDisplayName(" 秋日环线 ", "gpx_import", "track.gpx"))
        assertEquals("track.gpx", activityDisplayName("  ", "gpx_import", "track.gpx"))
        assertTrue(originalGpxShareEnabled("ready", busy = false, checking = false, helperApproved = true))
        assertFalse(originalGpxShareEnabled("missing", busy = false, checking = false, helperApproved = true))
        assertFalse(originalGpxShareEnabled("ready", busy = true, checking = false, helperApproved = true))
        assertFalse(originalGpxShareEnabled("ready", busy = false, checking = true, helperApproved = true))
        assertFalse(originalGpxShareEnabled("ready", busy = false, checking = false, helperApproved = false))
        assertTrue(dateLabel("2026-09-24", "source_time", "Asia/Shanghai", "gps_recording").contains("记录日期"))
        assertTrue(dateLabel("2026-09-24", "recorded_on", null, "gps_recording").contains("设备时间异常"))
    }
    @Test fun activityHistorySearchIncludesUserTitleAndOriginalNameWithSourceFilter() {
        assertTrue(activityMatchesFilter("秋日环线", "track-2025.gpx", "gpx_import", "秋日", ActivitySourceFilter.ALL))
        assertTrue(activityMatchesFilter(null, "track-2025.gpx", "gpx_import", "2025.GPX", ActivitySourceFilter.GPX_IMPORT))
        assertFalse(activityMatchesFilter("秋日环线", "track.gpx", "gpx_import", "秋日", ActivitySourceFilter.PHONE))
        assertTrue(activityMatchesFilter("秋日环线", "track.gpx", "gps_recording", "track", ActivitySourceFilter.ALL))
        assertFalse(activityMatchesFilter("秋日环线", "track.gpx", "gps_recording", "missing", ActivitySourceFilter.ALL))
        assertTrue(activityMatchesFilter("秋日环线", "track.gpx", "gps_recording", "   ", ActivitySourceFilter.PHONE))
        assertEquals("本机还没有活动记录。导入 GPX 或完成手机记录后会显示在这里。", historyEmptyMessage(0, 0))
        assertEquals("没有符合条件的活动。", historyEmptyMessage(4, 0))
        assertNull(historyEmptyMessage(4, 2))
        assertEquals("筛选结果 50 / 共 100 项活动", activityCountSummary(50, 100))
    }
    @Test fun trackPreviewStatesExplainEmptyAndDisconnectedPointsAndPreserveHistory() {
        assertEquals("原轨迹没有可绘制的轨迹点。", trackOutlineCaption(TrackOutline(emptyList(), 0, 0)))
        val onePoint = TrackOutline(
            listOf(TrackOutlineSegment(listOf(NormalizedTrackPoint(0.5f, 0.5f)))), 1, 1,
        )
        assertTrue(trackOutlineCaption(onePoint).contains("仅有 1 个轨迹点"))
        val disconnected = TrackOutline(
            listOf(
                TrackOutlineSegment(listOf(NormalizedTrackPoint(0f, 0f))),
                TrackOutlineSegment(listOf(NormalizedTrackPoint(1f, 1f))),
            ), 2, 2,
        )
        assertTrue(trackOutlineCaption(disconnected).contains("不跨段连线"))
        assertTrue(savedTrackLoadMessage(SavedTrackLoadResult.TrackFileMissing).orEmpty().contains("活动与统计摘要仍保留"))
        assertTrue(savedTrackLoadMessage(SavedTrackLoadResult.TrackFileCorrupt).orEmpty().contains("活动与统计摘要仍保留"))
        assertTrue(savedTrackLoadMessage(SavedTrackLoadResult.ActivityChanged).orEmpty().contains("过期路线"))
    }
    @Test fun cumulativeStatsKeepUnknownAndPartialExplicit() {
        val distance = sumKnown(listOf(Metric.known(1000.0, "m"), Metric.missing("m", "source_missing", "missing"),
            Metric.known(500.0, "m", 0.5, "partial")))
        assertEquals(1500.0, distance.value!!, 0.001)
        assertEquals(2, distance.knownCount)
        assertEquals(3, distance.activityCount)
        assertTrue(totalText(distance, "distance").contains("2/3"))
        assertTrue(totalText(distance, "distance").contains("部分有效样本"))
        assertTrue(totalText(sumKnown(listOf(Metric.missing("s", "source_missing", "missing"))), "total_time")
            .startsWith("未知"))
        assertEquals("1.0 小时", totalText(sumKnown(listOf(Metric.known(3600.0, "s"))), "total_time"))
    }
}
