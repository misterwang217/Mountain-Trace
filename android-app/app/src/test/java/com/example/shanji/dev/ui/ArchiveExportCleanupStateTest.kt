package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class ArchiveExportCleanupStateTest {
    private val busy = ImportScreenState(busy = true, loading = false,
        pendingArchiveRequestId = "request", pendingArchiveDisplayName = "archive.zip", selectedId = "existing")

    @Test fun copiedArchiveStaysSuccessfulWhenCleanupFails() {
        val saved = personalArchiveSuccessMessage(true)
        val failed = archiveExportCompletionState(busy, false, saved, null)
        assertEquals(saved, failed.message)
        assertTrue(failed.archiveExportCleanupPending)
        assertTrue(failed.error.orEmpty().contains("重试清理"))
        assertFalse(failed.busy)
        assertNull(failed.pendingArchiveRequestId)
        assertNull(failed.pendingArchiveDisplayName)
        assertEquals("existing", failed.selectedId)
        val retry = archiveExportCompletionState(failed.copy(busy = true), true, saved, null)
        assertFalse(retry.archiveExportCleanupPending)
        assertEquals(saved, retry.message)
        assertNull(retry.error)
    }

    @Test fun failedCopyCannotBecomeSuccessfulAfterCleanupRetry() {
        val error = personalArchiveCopyFailureMessage(true)
        val failed = archiveExportCompletionState(busy, false, null, error)
        assertNull(failed.message)
        assertTrue(failed.error.orEmpty().contains("目标文件可能不完整"))
        assertTrue(failed.error.orEmpty().contains("重试清理"))
        val retry = archiveExportCompletionState(failed, true, null, error)
        assertNull(retry.message)
        assertEquals(error, retry.error)
        assertFalse(retry.archiveExportCleanupPending)
    }

    @Test fun cancelledExportCannotReopenPickerAfterCleanup() {
        val message = "已取消，没有导出档案包。"
        val failed = archiveExportCompletionState(busy, false, message, null)
        val retry = archiveExportCompletionState(failed, true, message, null)
        assertEquals(message, retry.message)
        assertNull(retry.pendingArchiveRequestId)
        assertNull(retry.pendingArchiveDisplayName)
        assertNull(retry.error)
        assertFalse(retry.busy)
    }

    @Test fun pickerFailureRemainsAfterCleanupRetry() {
        val error = "无法打开系统保存窗口，档案包未导出。"
        val failed = archiveExportCompletionState(busy, false, null, error)
        val retry = archiveExportCompletionState(failed, true, null, error)
        assertNull(retry.message)
        assertEquals(error, retry.error)
        assertFalse(retry.archiveExportCleanupPending)
    }
}
