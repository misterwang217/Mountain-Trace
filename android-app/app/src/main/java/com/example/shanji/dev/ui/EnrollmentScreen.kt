package com.example.shanji.dev.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun EnrollmentScreen(model: CommunityViewModel) {
    val state = model.enrollmentState
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var invitation by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    fun clearSecrets() { password = ""; invitation = ""; token = "" }
    fun close() { clearSecrets(); email = ""; model.closeEnrollment() }
    fun choose(step: EnrollmentStep) { clearSecrets(); model.chooseEnrollment(step) }
    DisposableEffect(Unit) { onDispose { clearSecrets(); email = "" } }
    BackHandler { close() }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = { close() }) { Text("返回登录（不自动登录）") }
        Text("受邀注册与邮箱验证", style = MaterialTheme.typography.titleLarge)
        Text("注册需要受邀资格。密码、邀请码和验证码仅在当前输入框短暂保留，提交后清空；恢复邮件需重新输入密码。")
        Text("离页或进入后台会清空本页。已发送请求可能继续在服务端完成，不会自动取消、重发或登录。")
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.message?.let { Text(it) }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (state.step == EnrollmentStep.VERIFIED) {
            Text("验证状态已确认，请返回后手动登录。")
            return@Column
        }
        if (state.step != EnrollmentStep.VERIFY) {
            OutlinedTextField(email, { email = it.take(254) }, singleLine = true, enabled = !state.busy,
                label = { Text("邮箱") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it.take(128) }, singleLine = true, enabled = !state.busy,
                label = { Text(if (state.step == EnrollmentStep.REGISTER) "设置密码（12–128位）" else "重新输入注册时的密码") },
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
        }
        when (state.step) {
            EnrollmentStep.REGISTER -> {
                OutlinedTextField(invitation, { invitation = it.take(512) }, singleLine = true, enabled = !state.busy,
                    label = { Text("邀请码") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Button(enabled = !state.busy && email.isNotBlank() && password.length >= 12 && invitation.isNotBlank(), onClick = {
                    val suppliedPassword = password; val suppliedInvitation = invitation
                    clearSecrets(); model.registerEnrollment(email.trim(), suppliedPassword, suppliedInvitation)
                }) { Text("明确注册并请求验证邮件") }
            }
            EnrollmentStep.VERIFY -> {
                OutlinedTextField(token, { token = it.take(512) }, singleLine = true, enabled = !state.busy,
                    label = { Text("邮件中的验证码") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Button(enabled = !state.busy && token.isNotBlank(), onClick = {
                    val supplied = token; clearSecrets(); model.verifyEnrollment(supplied)
                }) { Text("明确验证邮箱") }
                Text("请使用最新邮件中的验证码。旧码可能已被替换；验证超时也可能已完成，可返回手动登录。")
            }
            EnrollmentStep.RESEND -> {
                Text("恢复重发不需要邀请码。注册结果未知或账号已创建但邮件失败时，先使用邮箱和原密码恢复，避免盲目重复注册。新码会替换旧码。")
                Button(enabled = !state.busy && email.isNotBlank() && password.length >= 12, onClick = {
                    val supplied = password; clearSecrets(); model.resendEnrollment(email.trim(), supplied)
                }) { Text("明确重新发送验证邮件") }
            }
            EnrollmentStep.VERIFIED -> Unit
        }
        TextButton(enabled = !state.busy, onClick = { choose(EnrollmentStep.VERIFY) }) { Text("已有邮件：输入最新验证码") }
        TextButton(enabled = !state.busy, onClick = { choose(EnrollmentStep.RESEND) }) { Text("邮件未收到／注册结果未知：恢复重发") }
        if (state.step != EnrollmentStep.REGISTER) TextButton(enabled = !state.busy, onClick = { choose(EnrollmentStep.REGISTER) }) {
            Text("尚未注册且有有效邀请：重新填写注册")
        }
    }
}
