package com.example.shanji.dev.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.unit.dp
import java.time.LocalDate

/** Inclusive saved activity dates. It never reads GPX or changes stored metadata. */
internal data class HistoryDateRange(val start: LocalDate? = null, val end: LocalDate? = null) {
    init { require(start == null || end == null || start <= end) { "开始日期不能晚于结束日期。" } }
    val active get() = start != null || end != null
    fun contains(savedDate: String?): Boolean {
        if (!active) return true
        val date = runCatching { LocalDate.parse(savedDate) }.getOrNull() ?: return false
        return (start == null || date >= start) && (end == null || date <= end)
    }
}

internal fun parseHistoryDateRange(start: String, end: String): HistoryDateRange {
    fun parse(text: String, label: String): LocalDate? {
        val value = text.trim()
        if (value.isEmpty()) return null
        val date = if (value.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
            runCatching { LocalDate.parse(value) }.getOrNull() else null
        require(date != null && date.year in 1..9999) { "${label}请输入有效日期，例如2026-10-08。" }
        return date
    }
    return HistoryDateRange(parse(start, "开始日期："), parse(end, "结束日期："))
}

@Composable
internal fun HistoryDateRangeDialog(start: String, end: String,
    onApply: (HistoryDateRange) -> Unit, onClose: () -> Unit) {
    var draftStart by rememberSaveable { mutableStateOf(start) }
    var draftEnd by rememberSaveable { mutableStateOf(end) }
    val parsed = runCatching { parseHistoryDateRange(draftStart, draftEnd) }
    AlertDialog(onDismissRequest = onClose, title = { Text("按日期范围筛选") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("包含起止当天；可只填一端。留空两端可清除范围。按活动已保存的日期筛选，日期未知的活动不在范围内。")
            OutlinedTextField(value = draftStart, onValueChange = { draftStart = it },
                label = { Text("开始日期（YYYY-MM-DD）") }, singleLine = true)
            OutlinedTextField(value = draftEnd, onValueChange = { draftEnd = it },
                label = { Text("结束日期（YYYY-MM-DD）") }, singleLine = true)
            parsed.exceptionOrNull()?.message?.let { Text(it) }
        }
    }, confirmButton = {
        TextButton(enabled = parsed.isSuccess, onClick = { onApply(parsed.getOrThrow()) }) { Text("应用范围") }
    }, dismissButton = { TextButton(onClick = onClose) { Text("取消") } })
}
