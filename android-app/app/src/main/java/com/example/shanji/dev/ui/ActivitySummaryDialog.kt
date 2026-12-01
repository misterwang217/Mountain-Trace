package com.example.shanji.dev.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.shanji.dev.data.SavedActivity

@Composable
internal fun ActivitySummaryDialog(item: SavedActivity, onClose: () -> Unit) {
    val context = LocalContext.current
    var includeNotes by remember(item.activity.id) { mutableStateOf(false) }
    var feedback by remember(item.activity.id) { mutableStateOf<String?>(null) }
    val text = activitySummaryText(item, includeNotes)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("预览活动文字摘要") },
        text = {
            Column(modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("只使用已保存的内容，未保存编辑不包含。复制或分享可能让其他应用看到文字，请先确认预览。",
                    style = MaterialTheme.typography.bodySmall)
                if (!item.activity.notes.isNullOrBlank()) {
                    Text("包含已保存备注（默认不包含）", style = MaterialTheme.typography.bodySmall)
                    Checkbox(checked = includeNotes, onCheckedChange = { includeNotes = it; feedback = null },
                        modifier = Modifier.semantics { contentDescription = "包含已保存备注" })
                }
                SelectionContainer {
                    Text(text)
                }
                OutlinedButton(onClick = {
                    feedback = try {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("山迹活动摘要", text))
                        "文字摘要已复制到系统剪贴板。"
                    } catch (_: Exception) { "复制失败，请重试。" }
                }) { Text("复制摘要") }
                OutlinedButton(onClick = {
                    feedback = try {
                        context.startActivity(Intent.createChooser(activitySummaryShareIntent(text), "分享活动文字摘要"))
                        "已打开系统分享面板，不代表已发送。"
                    } catch (_: Exception) { "无法打开系统分享面板，请重试或复制摘要。" }
                }) { Text("打开系统分享") }
                feedback?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
}
