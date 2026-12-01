package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalArchiveRestorePreview

internal fun restoreCancellationState(state: ImportScreenState, cleaned: Boolean): ImportScreenState = state.copy(
    busy = false,
    progress = "",
    archiveRestorePreview = null,
    archiveRestoreCleanupPending = !cleaned,
    message = if (cleaned) "已取消恢复，没有更改现有活动。" else null,
    error = if (cleaned) null else "恢复已取消，但临时文件清理尚未完成；请检查可用存储后重试清理。",
)

internal fun canConfirmPersonalArchiveRestore(state: ImportScreenState, preview: PersonalArchiveRestorePreview): Boolean =
    !state.busy && !state.loading && !state.archiveRestoreCleanupPending && state.archiveRestorePreview == preview

internal fun restoreFailureState(state: ImportScreenState, cleaned: Boolean, failureMessage: String): ImportScreenState =
    restoreCleanupState(state, cleaned, null, failureMessage)

internal fun restoreCleanupState(
    state: ImportScreenState,
    cleaned: Boolean,
    outcomeMessage: String?,
    outcomeError: String?,
): ImportScreenState = state.copy(
    busy = false,
    progress = "",
    archiveRestorePreview = null,
    archiveRestoreCleanupPending = !cleaned,
    message = outcomeMessage,
    error = if (cleaned) outcomeError else listOfNotNull(outcomeError,
        "恢复临时文件清理尚未完成，请重试清理。").joinToString(" "),
)
