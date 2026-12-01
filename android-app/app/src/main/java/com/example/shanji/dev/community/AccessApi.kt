package com.example.shanji.dev.community

import com.example.shanji.dev.domain.track.sha256
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject

data class AdminInvite(val id: String, val remaining: Int, val expiresAt: Double, val revoked: Boolean)
data class AdminUser(val userId: String, val verified: Boolean, val active: Boolean, val isAdmin: Boolean)
data class IdentityAuditEntry(val id: Long, val actor: String, val action: String, val subject: String,
    val reason: String, val at: Double) {
    override fun toString() = "IdentityAuditEntry(id=$id, action=$action, private reason redacted)"
}

/** The caller may retain a code only for its explicit in-memory creation/recovery flow. */
object InviteCodes {
    fun create(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
    fun hash(code: String): String {
        if (!code.matches(Regex("[A-Za-z0-9_-]{43}"))) throw CommunityException("invalid_access_request")
        return sha256(code.toByteArray(Charsets.UTF_8))
    }
}

internal object AccessWire {
    fun id(value: String) { if (!PublicationWire.validId(value)) invalidRequest() }
    fun hash(value: String) { if (!value.matches(Regex("[0-9a-f]{64}"))) invalidRequest() }
    fun reason(value: String) = value.trim().also { if (it.isBlank() || it.length > 500) invalidRequest() }
    fun keys(value: JSONObject, expected: Set<String>) { if (value.keys().asSequence().toSet() != expected) fail() }
    private fun string(value: JSONObject, name: String): String = value.opt(name) as? String ?: fail()
    private fun bool(value: JSONObject, name: String): Boolean = value.opt(name) as? Boolean ?: fail()
    private fun real(value: JSONObject, name: String): Double = (value.opt(name) as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 } ?: fail()
    private fun integer(value: JSONObject, name: String): Long = (value.opt(name) as? Number)?.toString()?.toLongOrNull() ?: fail()
    fun invite(value: JSONObject, expectedHash: String? = null): AdminInvite {
        keys(value, setOf("code_hash", "remaining", "expires_at", "revoked"))
        val result = AdminInvite(string(value, "code_hash"), integer(value, "remaining").also { if (it !in 0L..100L) fail() }.toInt(),
            real(value, "expires_at"), bool(value, "revoked"))
        if (!result.id.matches(Regex("[0-9a-f]{64}")) || expectedHash != null && result.id != expectedHash) fail()
        return result
    }
    fun user(value: JSONObject, expectedId: String): AdminUser {
        keys(value, setOf("user_id", "verified", "active", "is_admin"))
        val result = AdminUser(string(value, "user_id"), bool(value, "verified"), bool(value, "active"), bool(value, "is_admin"))
        if (!PublicationWire.validId(result.userId) || result.userId != expectedId) fail()
        return result
    }
    fun audit(value: JSONObject): IdentityAuditEntry {
        keys(value, setOf("id", "actor", "action", "subject", "reason", "at"))
        val result = IdentityAuditEntry(integer(value, "id"), string(value, "actor"), string(value, "action"),
            string(value, "subject"), string(value, "reason"), real(value, "at"))
        if (result.id <= 0 || !PublicationWire.validId(result.actor) || result.reason.length > 1000 ||
            result.action !in setOf("create_invite", "revoke_invite", "restrict")) fail()
        if (result.action == "restrict") { if (!PublicationWire.validId(result.subject)) fail() }
        else if (!result.subject.matches(Regex("[0-9a-f]{64}"))) fail()
        return result
    }
    fun invalidRequest(): Nothing = throw CommunityException("invalid_access_request")
    private fun fail(): Nothing = throw CommunityException("invalid_access_response")
}
