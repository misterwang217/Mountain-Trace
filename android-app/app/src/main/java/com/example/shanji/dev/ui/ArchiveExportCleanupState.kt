package com.example.shanji.dev.ui

/** Keep the export outcome independent from cleaning its private temporary ZIP. */
internal fun archiveExportCompletionState(
    state: ImportScreenState,
    cleaned: Boolean,
    outcomeMessage: String?,
    outcomeError: String?,
): ImportScreenState = state.copy(
    busy = false,
    progress = "",
    pendingArchiveRequestId = null,
    pendingArchiveDisplayName = null,
    archiveExportCleanupPending = !cleaned,
    message = outcomeMessage,
    error = if (cleaned) outcomeError else listOfNotNull(outcomeError,
        "本机临时档案文件未能清理；请检查可用存储后重试清理。").joinToString(" "),
)
