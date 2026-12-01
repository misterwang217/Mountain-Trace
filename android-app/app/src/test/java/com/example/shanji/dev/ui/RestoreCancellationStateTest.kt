package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalArchiveRestorePreview
import org.junit.Assert.*
import org.junit.Test

class RestoreCancellationStateTest {
    private val preview = PersonalArchiveRestorePreview("restore", 1, 1, 0, 0, 0, 0)

    @Test fun failedCleanupRequiresRetryAndBlocksConfirmation() {
        val current = ImportScreenState(loading = false, busy = true, archiveRestorePreview = preview,
            selectedId = "existing", progress = "正在清理", message = "旧消息")
        val failed = restoreCancellationState(current, false)
        assertFalse(failed.busy)
        assertEquals("", failed.progress)
        assertNull(failed.archiveRestorePreview)
        assertNull(failed.message)
        assertTrue(failed.archiveRestoreCleanupPending)
        assertTrue(failed.error.orEmpty().contains("重试清理"))
        assertEquals(current.selectedId, failed.selectedId)
        assertEquals(current.activities, failed.activities)
        assertFalse(canConfirmPersonalArchiveRestore(failed, preview))
        assertFalse(canConfirmPersonalArchiveRestore(failed.copy(archiveRestorePreview = preview), preview))
        val cleaned = restoreCancellationState(failed.copy(busy = true), true)
        assertFalse(cleaned.archiveRestoreCleanupPending)
        assertNull(cleaned.error)
        assertTrue(cleaned.message.orEmpty().contains("已取消恢复"))
        assertFalse(canConfirmPersonalArchiveRestore(cleaned, preview))
    }

    @Test fun confirmationRequiresTheCurrentReadyPreview() {
        val ready = ImportScreenState(loading = false, archiveRestorePreview = preview)
        assertTrue(canConfirmPersonalArchiveRestore(ready, preview))
        assertFalse(canConfirmPersonalArchiveRestore(ready.copy(busy = true), preview))
        assertFalse(canConfirmPersonalArchiveRestore(ready.copy(loading = true), preview))
        assertFalse(canConfirmPersonalArchiveRestore(ready, preview.copy(restoreId = "stale")))
    }

    @Test fun restoreFailureKeepsPrimaryReasonAndCleanupWarning() {
        val current = ImportScreenState(loading = false, busy = true, archiveRestorePreview = preview)
        val failed = restoreFailureState(current, false, "档案已变化，请重新预览。")
        assertNull(failed.message)
        assertTrue(failed.archiveRestoreCleanupPending)
        assertTrue(failed.error.orEmpty().contains("档案已变化"))
        assertTrue(failed.error.orEmpty().contains("重试清理"))
        val cleaned = restoreFailureState(current, true, "档案已变化，请重新预览。")
        assertFalse(cleaned.archiveRestoreCleanupPending)
        assertEquals("档案已变化，请重新预览。", cleaned.error)
        assertNull(cleaned.message)
    }
}
