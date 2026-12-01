package com.example.shanji.dev.ui

import com.example.shanji.dev.data.ActivityRouteSnapshotRow
import com.example.shanji.dev.domain.track.sha256
import org.junit.Assert.*
import org.junit.Test

class ActivityReferenceSnapshotTest {
    @Test fun unknownNoneLoadingAndFailureStayDistinct() {
        assertTrue(referenceSnapshotLines(null, true, false).single().contains("未知"))
        assertTrue(referenceSnapshotLines(ActivityRouteSnapshotRow("s", "none", 1), true, false).single().contains("未选择"))
        assertTrue(referenceSnapshotLines(null, false, false).single().contains("读取"))
        assertTrue(referenceSnapshotLines(null, true, true).single().contains("失败"))
    }
    @Test fun revisionAndVersionBelongToVerifiedSnapshot() {
        val content = "synthetic".toByteArray()
        val snapshot = ActivityRouteSnapshotRow("s", "referenced", 1, "r", "Plan", 3,
            content, sha256(content), "remote", "v2", sha256(content))
        val lines = referenceSnapshotLines(snapshot, true, false)
        assertTrue(lines.contains("本地修订：3"))
        assertTrue(lines.contains("来源版本：v2"))
        assertTrue(lines.any { it.contains("与来源版本一致") })
        assertTrue(referenceSnapshotLines(snapshot.copy(title = "Renamed", localRevision = 9), true, false)
            .any { it.contains("与来源版本一致") })
        assertTrue(referenceSnapshotLines(snapshot.copy(sourceSha256 = "0".repeat(64)), true, false)
            .any { it.contains("已在本地修改") })
        assertTrue(lines.any { it.contains(sha256(content)) })
        assertTrue(referenceSnapshotLines(snapshot.copy(gpxBytes = byteArrayOf(0)), true, false).single().contains("校验失败"))
    }
}
