package com.example.shanji.dev.ui

/** No save on detection, unavailable originals, or while another operation owns the screen. */
internal fun duplicateSaveCanStart(candidateAvailable: Boolean, busy: Boolean, loading: Boolean,
    explicitlyConfirmed: Boolean): Boolean = candidateAvailable && !busy && !loading && explicitlyConfirmed

internal fun duplicateCancelMessage(saveAttempted: Boolean): String = if (saveAttempted)
    "已关闭选择。另存结果尚未确认，请重新检查本地档案；已有活动未被覆盖。"
else "已取消重复导入，没有新增或修改活动。"
