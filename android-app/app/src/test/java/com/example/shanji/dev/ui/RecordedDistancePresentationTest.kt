package com.example.shanji.dev.ui

import com.example.shanji.dev.domain.track.*
import org.junit.Assert.*
import org.junit.Test

class RecordedDistancePresentationTest {
    @Test fun missingAssessmentIsExplicitRatherThanZeroAnomalies() {
        val text = recordedDistanceAuditLines(null).joinToString()
        assertTrue(text.contains("暂不可用"))
        assertTrue(text.contains("不能据此认定没有"))
    }
    @Test fun cleanConnectionsStillCannotCertifyTruePositionOrCorrectedMileage() {
        val text = recordedDistanceAuditLines(RecordedDistanceAudit(
            RecordedDistancePart(20,400.0),RecordedDistancePart(0,0.0),RecordedDistancePart(0,0.0))).joinToString()
        assertTrue(text.contains("整体偏移"))
        assertTrue(text.contains("不是校正里程"))
        assertFalse(text.contains("定位准确"))
    }
    @Test fun uncertainConnectionsShowExclusiveCausesAndKeepOriginalStatistics() {
        val text = recordedDistanceAuditLines(RecordedDistanceAudit(
            RecordedDistancePart(120,800.0),RecordedDistancePart(4,1200.0),RecordedDistancePart(2,90.0))).joinToString()
        assertTrue(text.contains("126 条连接"))
        assertTrue(text.contains("超过30秒"))
        assertTrue(text.contains("未确认点"))
        assertTrue(text.contains("重叠原因只计一次"))
        assertTrue(text.contains("原轨迹与活动统计保持"))
    }
}
