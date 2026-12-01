package com.example.shanji.dev.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun PhotoCaptionDialog(
    photo: ActivityPhotoPreview,
    busy: Boolean,
    canSave: Boolean,
    savedId: String?,
    message: String?,
    error: String?,
    onSave: (String?, String) -> Unit,
    onClose: () -> Unit,
) {
    var draft by rememberSaveable(photo.photoId) { mutableStateOf(photo.caption.orEmpty()) }
    var expectedCaption by rememberSaveable(photo.photoId) { mutableStateOf(photo.caption) }
    var inputRejected by rememberSaveable(photo.photoId) { mutableStateOf(false) }
    var confirmDiscard by rememberSaveable(photo.photoId) { mutableStateOf(false) }
    var submittedCaption by rememberSaveable(photo.photoId) { mutableStateOf<String?>(null) }
    LaunchedEffect(busy, savedId) {
        if (!busy) {
            if (savedId == photo.photoId) submittedCaption?.let { expectedCaption = normalizedPhotoCaption(it) }
            submittedCaption = null
        }
    }
    fun requestClose() {
        when (photoCaptionCloseAction(busy, draft, expectedCaption)) {
            PhotoCaptionCloseAction.BLOCK -> Unit
            PhotoCaptionCloseAction.CONFIRM_DISCARD -> confirmDiscard = true
            PhotoCaptionCloseAction.CLOSE -> onClose()
        }
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("放弃未保存的照片说明？") },
            text = { Text("说明尚未保存。放弃后会关闭编辑，已保存的说明和照片仍保留。") },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                confirmDiscard = false
                onClose()
            }) { Text("放弃修改") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("继续编辑") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = ::requestClose,
        title = { Text("编辑照片说明") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text("说明保存在本机档案，主动导出的个人档案包也会包含说明。未保存时关闭会先询问是否放弃修改。")
                OutlinedTextField(value = draft, onValueChange = {
                    inputRejected = it.length > PHOTO_CAPTION_LIMIT
                    if (!inputRejected) draft = it
                },
                    isError = inputRejected,
                    supportingText = {
                        if (inputRejected) Text("输入超过 500 字，本次输入未采用，原草稿已保留。")
                    },
                    enabled = !busy, modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8,
                    label = { Text("照片说明（最多 500 字）") })
                Text("${draft.length}/500 字；留空清除说明。", style = MaterialTheme.typography.bodySmall)
                Text(if (normalizedPhotoCaption(draft) != expectedCaption) "说明未保存" else "说明与本机一致",
                    style = MaterialTheme.typography.bodySmall)
                if (busy) Text("正在保存，请稍候…")
                message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(enabled = !busy && canSave && !inputRejected && normalizedPhotoCaption(draft) != expectedCaption,
            onClick = { submittedCaption = draft; onSave(expectedCaption, draft) }) { Text("保存说明") } },
        dismissButton = { TextButton(enabled = !busy, onClick = ::requestClose) { Text("关闭") } },
    )
}
