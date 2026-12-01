package com.example.shanji.dev.ui

import com.example.shanji.dev.data.*
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class RecoveryMetadataTest {
    private val start = Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
    private val inspection = RecoveryInspection("session", 1, "paused", "primary", 1, 1, 0,
        "v1", JournalTail.CLEAN, 1, 1, true, 0, 100, "hash", RecoveryInspectionStatus.READY,
        setOf(RecoveryAction.RESUME, RecoveryAction.FINISH), null, start, start + 60_000)
    private val state = RecordUiState(phase = RecordPhase.RECOVERY_REQUIRED, activeSessionId = "session",
        recoveryInspection = inspection)

    @Test fun metadataShowsActualTimesTimezoneAndIntegrityBoundaries() {
        val lines = recoveryMetadataLines(state, ZoneId.of("Asia/Shanghai")).joinToString("\n")
        assertTrue(lines.contains("2026-10-01 08:00:00（Asia/Shanghai）"))
        assertTrue(lines.contains("2026-10-01 08:01:00"))
        assertTrue(lines.contains("已核对一致"))
        assertTrue(lines.contains("日志尾部：完整"))
        assertTrue(lines.contains("不是最后 GPS 点"))
    }

    @Test fun missingTimesAndUncheckedIntegrityRemainUnknown() {
        val old = inspection.copy(startedAtMs = null, lastCheckpointAtMs = null,
            journalTail = null, confirmedPrefixMatches = null)
        val text = recoveryMetadataLines(state.copy(recoveryInspection = old), ZoneId.of("UTC")).joinToString()
        assertTrue(text.contains("未知"))
        assertTrue(text.contains("尚未确认"))
        assertFalse(text.contains("1970"))
        assertEquals("未知（尚无确认时间）", recoveryTimeText(-1, ZoneId.of("UTC")))
    }

    @Test fun staleSessionPendingCheckAndNonRecoveryPhaseCannotDisplayReceiptMetadata() {
        assertTrue(recoveryMetadataLines(state.copy(activeSessionId = "other")).isEmpty())
        assertTrue(recoveryMetadataLines(state.copy(recoveryCheckPending = true)).isEmpty())
        assertTrue(recoveryMetadataLines(state.copy(phase = RecordPhase.COMPLETED)).isEmpty())
        assertTrue(recoveryMetadataLines(state.copy(recoveryInspection = null)).isEmpty())
    }

    @Test fun backwardClockWarnsWithoutChangingAllowedActionsOrInventingDuration() {
        val old = inspection.copy(lastCheckpointAtMs = start - 1000, confirmedPrefixMatches = false)
        val text = recoveryMetadataLines(state.copy(recoveryInspection = old)).joinToString()
        assertTrue(text.contains("不一致"))
        assertTrue(text.contains("设备时钟可能发生变化"))
        assertEquals(inspection.allowedActions, old.allowedActions)
    }
}
