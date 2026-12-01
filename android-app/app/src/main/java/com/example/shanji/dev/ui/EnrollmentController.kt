package com.example.shanji.dev.ui

import com.example.shanji.dev.community.CommunityClient
import com.example.shanji.dev.community.CommunityException
import com.example.shanji.dev.community.EnrollmentResult
import com.example.shanji.dev.community.EnrollmentOutcome
import java.util.concurrent.Executor

enum class EnrollmentStep { REGISTER, VERIFY, RESEND, VERIFIED }
data class EnrollmentUiState(
    val active: Boolean = false,
    val step: EnrollmentStep = EnrollmentStep.REGISTER,
    val busy: Boolean = false,
    val error: String? = null,
    val message: String? = null,
)

/** No credentials or verification tokens enter state. Requests are explicit and never retried automatically. */
internal class EnrollmentController(
    private val client: CommunityClient?,
    private val worker: Executor,
    private val post: (() -> Unit) -> Unit,
    private val changed: (EnrollmentUiState) -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private var current = EnrollmentUiState()
    val state: EnrollmentUiState get() = synchronized(lock) { current }

    fun open() = synchronized(lock) {
        generation++
        update(EnrollmentUiState(active = true, error = if (client == null) "社区服务尚未配置。" else null))
    }
    fun close() = synchronized(lock) { generation++; update(EnrollmentUiState()) }
    fun choose(step: EnrollmentStep) = synchronized(lock) {
        if (!current.active || current.busy || step == EnrollmentStep.VERIFIED) return@synchronized
        generation++
        update(current.copy(step = step, error = null, message = null))
    }

    fun register(email: String, password: String, invitation: String) = synchronized(lock) {
        if (!ready()) return@synchronized
        start(EnrollmentStep.REGISTER) { checkNotNull(client).register(email, password, invitation) }
    }
    fun verify(token: String) = synchronized(lock) {
        if (!ready()) return@synchronized
        start(EnrollmentStep.VERIFY) { checkNotNull(client).verifyEmail(token) }
    }
    fun resend(email: String, password: String) = synchronized(lock) {
        if (!ready()) return@synchronized
        start(EnrollmentStep.RESEND) { checkNotNull(client).resendVerification(email, password) }
    }

    private fun ready() = current.active && !current.busy && client != null && client.account() == null
    private fun live(request: Long) = current.active && generation == request
    private fun update(value: EnrollmentUiState) { current = value; changed(value) }
    private fun start(operation: EnrollmentStep, work: () -> EnrollmentResult) {
        val request = ++generation
        update(current.copy(step = operation, busy = true, error = null, message = null))
        worker.execute {
            if (!synchronized(lock) { live(request) && client?.account() == null }) return@execute
            val result = runCatching(work)
            post { synchronized(lock) {
                if (!live(request)) return@synchronized
                if (client?.account() != null) { generation++; update(EnrollmentUiState()); return@synchronized }
                result.fold({ completed(operation, it) }, { failure -> failed(operation, (failure as? CommunityException)?.code) })
            } }
        }
    }
    private fun completed(operation: EnrollmentStep, result: EnrollmentResult) {
        when (result.outcome) {
            EnrollmentOutcome.REGISTERED -> update(current.copy(busy = false, step = EnrollmentStep.VERIFY,
                error = null, message = "账号已创建，验证邮件已交给投递服务，不代表已收到。请输入邮件中的验证码，未收到时可重新输入邮箱和密码恢复重发。"))
            EnrollmentOutcome.VERIFIED, EnrollmentOutcome.ALREADY_VERIFIED -> update(current.copy(busy = false, step = EnrollmentStep.VERIFIED,
                error = null, message = "邮箱已确认验证。请返回登录页，重新输入邮箱和密码手动登录。"))
            EnrollmentOutcome.RESENT -> update(current.copy(busy = false, step = EnrollmentStep.VERIFY,
                error = null, message = "新验证邮件已交给投递服务，旧验证码已失效。请使用最新邮件中的验证码；尚未确认实际收件。"))
            EnrollmentOutcome.DELIVERY_FAILED -> update(current.copy(busy = false, step = EnrollmentStep.RESEND,
                message = null, error = if (operation == EnrollmentStep.REGISTER && result.registrationCommitted == true)
                    "账号已创建，但验证邮件投递失败。不要再次消耗邀请码；请稍后重新输入邮箱和原密码，明确请求新验证邮件。"
                else "验证邮件投递失败，新码已替换旧码。请稍后重新输入邮箱和密码请求新邮件；不会自动发送。"))
            EnrollmentOutcome.DELIVERY_UNAVAILABLE -> update(current.copy(busy = false, message = null,
                error = "邮件服务尚未配置，本次未创建账号或替换验证码。请稍后重新填写并明确操作。"))
            EnrollmentOutcome.COOLDOWN -> update(current.copy(busy = false, message = null,
                error = "验证邮件请求受限，请至少等待 ${result.retryAfterSeconds ?: 60} 秒后重新输入邮箱和密码并明确发送。不会自动重试。"))
            EnrollmentOutcome.REJECTED -> failed(operation, result.errorCode)
            EnrollmentOutcome.UNKNOWN -> failed(operation, null)
        }
    }
    private fun failed(operation: EnrollmentStep, code: String?) {
        val recover = operation == EnrollmentStep.REGISTER && code !in setOf("invalid_registration", "invalid_invitation", "request_rejected", "bad_request", "invalid_request", "invalid_enrollment_input", "forbidden", "unauthorized")
        val next = if (recover) EnrollmentStep.RESEND else operation
        val message = when {
            code == "stale_request" -> "页面或登录状态已变化，请返回登录页；已发送的请求仍可能完成。"
            operation == EnrollmentStep.REGISTER && code == "conflict" -> "该邮箱可能已有账号。请使用原密码恢复重发验证邮件；已验证账号可返回手动登录。"
            operation == EnrollmentStep.VERIFY && code != null -> "此验证码未获确认，可能过期、已使用、被替换或账号受限；这不说明邮箱尚未验证。若此前请求超时，验证可能已完成，可返回手动登录，或重新输入凭据恢复重发。"
            operation == EnrollmentStep.RESEND && code in setOf("unauthorized", "forbidden", "invalid_credentials") -> "邮箱或密码不适用于邮件恢复，或账号不可用。请重新输入；已验证账号可返回手动登录。"
            code in setOf("invalid_registration", "invalid_invitation", "request_rejected", "bad_request", "invalid_request", "invalid_enrollment_input", "forbidden", "unauthorized") -> "请求未被接受，请核对邮箱、密码和邀请码。敏感输入已清空；此前注册未知时应先选择恢复重发。"
            else -> when (operation) {
                EnrollmentStep.REGISTER -> "注册结果未知：账号可能已创建、邀请码可能已使用。不要直接再次注册；请重新输入邮箱和原密码恢复重发验证邮件，或返回手动登录。已发送请求可能仍在服务端完成。"
                EnrollmentStep.RESEND -> "重新发送结果未知，新码可能已替换旧码。请检查最新邮件；再次发送须重新输入邮箱和密码并明确操作。已验证时可返回手动登录。"
                else -> "验证结果未知，验证码可能已消费且邮箱已验证。可返回手动登录，或重新输入凭据恢复重发；不会自动登录。"
            }
        }
        update(current.copy(busy = false, step = next, error = message, message = null))
    }
}
