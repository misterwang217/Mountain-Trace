package com.example.shanji.dev.community

import org.json.JSONObject

enum class EnrollmentOutcome {
    REGISTERED, VERIFIED, RESENT, ALREADY_VERIFIED,
    DELIVERY_UNAVAILABLE, DELIVERY_FAILED, COOLDOWN, REJECTED, UNKNOWN,
}

/** Safe acknowledgement only: never contains an email, password, invite, token or raw error body. */
data class EnrollmentResult(
    val outcome: EnrollmentOutcome,
    val userId: String? = null,
    val registrationCommitted: Boolean? = null,
    val verificationCommitted: Boolean? = null,
    val retryAfterSeconds: Int? = null,
    val errorCode: String? = null,
)

internal enum class EnrollmentAction { REGISTER, VERIFY, RESEND }

internal object EnrollmentWire {
    fun credentials(email: String, password: String): String = email.trim().also {
        if (it.length !in 3..254 || it.count { character -> character == '@' } != 1 || it.any(Char::isWhitespace) ||
            password.length !in 12..128) throw CommunityException("invalid_enrollment_input")
    }
    fun token(value: String): String = value.trim().also {
        if (!it.matches(Regex("[A-Za-z0-9_-]{43}"))) throw CommunityException("invalid_enrollment_input")
    }
    fun parse(action: EnrollmentAction, status: Int, value: JSONObject): EnrollmentResult {
        if (action == EnrollmentAction.VERIFY && status == 200) {
            keys(value, setOf("user_id"))
            return EnrollmentResult(EnrollmentOutcome.VERIFIED, user(value))
        }
        if ((action == EnrollmentAction.REGISTER && status == 202) ||
            (action == EnrollmentAction.RESEND && status in setOf(200, 202))) {
            keys(value, setOf("user_id", "verification_required"))
            val required = value.opt("verification_required") as? Boolean ?: invalid()
            if (required != (status == 202)) invalid()
            val outcome = if (action == EnrollmentAction.REGISTER) EnrollmentOutcome.REGISTERED
                else if (required) EnrollmentOutcome.RESENT else EnrollmentOutcome.ALREADY_VERIFIED
            return EnrollmentResult(outcome, user(value),
                registrationCommitted = if (action == EnrollmentAction.REGISTER) true else null,
                verificationCommitted = if (action == EnrollmentAction.RESEND && required) true else null)
        }
        if (status == 503 && action != EnrollmentAction.VERIFY) {
            val field = if (action == EnrollmentAction.REGISTER) "registration_committed" else "verification_committed"
            keys(value, setOf("error", field))
            val committed = value.opt(field) as? Boolean ?: invalid()
            val code = value.opt("error") as? String ?: invalid()
            val outcome = when {
                code == "verification_delivery_unavailable" && !committed -> EnrollmentOutcome.DELIVERY_UNAVAILABLE
                code == "verification_delivery_failed" && committed -> EnrollmentOutcome.DELIVERY_FAILED
                else -> invalid()
            }
            return EnrollmentResult(outcome,
                registrationCommitted = if (action == EnrollmentAction.REGISTER) committed else null,
                verificationCommitted = if (action == EnrollmentAction.RESEND) committed else null, errorCode = code)
        }
        if (action == EnrollmentAction.RESEND && status == 429) {
            keys(value, setOf("error", "retry_after", "verification_committed"))
            if (value.opt("error") != "verification_limited" || value.opt("verification_committed") != false) invalid()
            val retry = (value.opt("retry_after") as? Number)?.toString()?.toIntOrNull() ?: invalid()
            if (retry !in 1..86400) invalid()
            return EnrollmentResult(EnrollmentOutcome.COOLDOWN, verificationCommitted = false,
                retryAfterSeconds = retry, errorCode = "verification_limited")
        }
        if (status in setOf(400, 401, 403, 409)) {
            val expected = if (action == EnrollmentAction.RESEND && status == 401)
                setOf("error", "verification_committed") else setOf("error")
            keys(value, expected)
            if ("verification_committed" in expected && value.opt("verification_committed") != false) invalid()
            val code = when (status) { 400 -> "invalid_request"; 401 -> "unauthorized"; 403 -> "forbidden"; else -> "conflict" }
            if (value.opt("error") != code) invalid()
            return EnrollmentResult(EnrollmentOutcome.REJECTED,
                registrationCommitted = if (action == EnrollmentAction.REGISTER) false else null,
                verificationCommitted = if (action == EnrollmentAction.RESEND && status == 401) false else null,
                errorCode = code)
        }
        return EnrollmentResult(EnrollmentOutcome.UNKNOWN, errorCode = "enrollment_result_unknown")
    }
    private fun keys(value: JSONObject, expected: Set<String>) {
        if (value.keys().asSequence().toSet() != expected) invalid()
    }
    private fun user(value: JSONObject): String = (value.opt("user_id") as? String)?.takeIf {
        it.matches(Regex("[0-9a-f]{32}"))
    } ?: invalid()
    private fun invalid(): Nothing = throw CommunityException("invalid_enrollment_response")
}
