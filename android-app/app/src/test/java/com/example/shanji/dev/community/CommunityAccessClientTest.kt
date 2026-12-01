package com.example.shanji.dev.community

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CommunityAccessClientTest {
    private val admin = "a".repeat(32)
    private val member = "b".repeat(32)
    private val code = "s".repeat(43)
    private val hash = InviteCodes.hash(code)
    private fun json(value: JSONObject, status: Int = 200) = CommunityResponse(status,
        mapOf("Content-Type" to "application/json"), value.toString().toByteArray())
    private fun invitation(id: String = hash, revoked: Boolean = false, remaining: Int = 2) = JSONObject()
        .put("code_hash", id).put("remaining", remaining).put("expires_at", 4600.0).put("revoked", revoked)
    private fun user(id: String = member, active: Boolean = true) = JSONObject().put("user_id", id)
        .put("verified", true).put("active", active).put("is_admin", false)
    private fun audit(id: Long = 1) = JSONObject().put("id", id).put("actor", admin).put("action", "restrict")
        .put("subject", member).put("reason", "Private controlled reason").put("at", 1000.0)
    private fun authenticated(work: (CommunityRequest) -> CommunityResponse): CommunityClient =
        CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path.endsWith("/login")) json(JSONObject().put("access_token", "synthetic_" + "x".repeat(32))
                .put("token_type", "Bearer").put("expires_in", 3600).put("user_id", admin)) else work(request)
        }).also { it.login("admin@example.test", "synthetic-password") }

    @Test fun explicitCreationBindsSecretReceiptToHashThenReadsStateWithoutLeakingIt() {
        val requests = mutableListOf<CommunityRequest>()
        val client = authenticated { request ->
            requests += request
            if (request.method == "POST") json(JSONObject().put("invite_code", code), 201) else json(invitation())
        }
        val result = client.createInvite(code, 2, 3600)
        assertEquals(hash, result.id)
        assertEquals(2, result.remaining)
        val body = JSONObject(String(requests.first().body!!, Charsets.UTF_8))
        assertEquals(code, body.getString("invite_code"))
        assertEquals(2, body.getInt("uses"))
        assertEquals(3600, body.getInt("ttl"))
        assertEquals("/v1/admin/invites/$hash", requests.last().url.path)
        assertFalse(result.toString().contains(code))
        assertFalse(requests.first().toString().contains(code))
        val generated = InviteCodes.create()
        assertTrue(generated.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertEquals(64, InviteCodes.hash(generated).length)
        assertNotEquals(generated, InviteCodes.create())
    }

    @Test fun unknownCreationRecoversByExactHashAndExplicitRetryUsesIdenticalCodeAndParameters() {
        var lost = true
        val posts = mutableListOf<CommunityRequest>()
        val client = authenticated { request ->
            if (request.method == "POST") {
                posts += request
                if (lost) throw IOException("response lost")
                json(JSONObject().put("invite_code", code), 201)
            } else json(invitation(remaining = 1))
        }
        assertThrows(CommunityException::class.java) { client.createInvite(code, 2, 3600) }
        assertEquals(1, client.adminInvite(hash).remaining)
        lost = false
        assertEquals(hash, client.createInvite(code, 2, 3600).id)
        assertArrayEquals(posts[0].body, posts[1].body)
        assertEquals(2, posts.size)
    }

    @Test fun mutationsReadExactTargetAndNeverCallContentOrPersonalEndpoints() {
        var revoked = false
        var active = true
        val requests = mutableListOf<CommunityRequest>()
        val client = authenticated { request ->
            requests += request
            when {
                request.url.path.endsWith("/revoke") -> { revoked = true; CommunityResponse(204) }
                request.url.path.endsWith("/restrict") -> { active = false; CommunityResponse(204) }
                request.url.path.startsWith("/v1/admin/invites/") -> json(invitation(revoked = revoked))
                else -> json(user(active = active))
            }
        }
        val invite = client.adminInvite(hash)
        assertTrue(client.revokeInvite(invite).revoked)
        val before = client.adminUser(member)
        assertFalse(client.restrictUser(before, "  Controlled restriction  ").active)
        val sent = JSONObject(String(requests.first { it.url.path.endsWith("/restrict") }.body!!, Charsets.UTF_8))
        assertEquals("Controlled restriction", sent.getString("reason"))
        assertTrue(requests.all { it.url.path.startsWith("/v1/admin/") })
    }

    @Test fun invalidInputsAndSelfRestrictionNeverSendMutation() {
        var sent = 0
        val client = authenticated { sent++; json(user()) }
        for (call in listOf<() -> Any>(
            { client.createInvite("invalid", 1, 3600) }, { client.createInvite(code, 0, 3600) },
            { client.createInvite(code, 1, 604801) }, { client.adminInvite("../other") },
            { client.adminUser("../other") }, { client.restrictUser(AdminUser(admin, true, true, true), "reason") },
            { client.restrictUser(AdminUser(member, true, true, false), " ") },
            { client.restrictUser(AdminUser(member, true, true, false), "x".repeat(501)) })) {
            assertThrows(CommunityException::class.java) { call() }
        }
        assertEquals(0, sent)
    }

    @Test fun strictIdentityAndSafeFieldsRejectHashUserRoleAndAuditInjection() {
        var value = invitation()
        val client = authenticated { request ->
            if (request.method == "POST") json(value, 201) else json(value)
        }
        for (bad in listOf(invitation("0".repeat(64)), invitation().put("invite_code", code),
            invitation().put("remaining", -1), invitation().put("revoked", 1))) {
            value = bad
            assertThrows(CommunityException::class.java) { client.adminInvite(hash) }
        }
        value = JSONObject().put("invite_code", "q".repeat(43))
        assertThrows(CommunityException::class.java) { client.createInvite(code, 2, 3600) }
        for (bad in listOf(user(admin), user().put("email", "private@example.test"), user().put("active", 1))) {
            value = bad
            assertThrows(CommunityException::class.java) { client.adminUser(member) }
        }
        for (bad in listOf(audit().put("password", "secret"), audit().put("action", "unknown"), audit().put("id", 1.5))) {
            value = JSONObject().put("items", JSONArray().put(bad))
            assertThrows(CommunityException::class.java) { client.identityAudit() }
        }
    }

    @Test fun listPaginationUsesBoundedSafeRowsAndAuditDescendingOrder() {
        val requests = mutableListOf<CommunityRequest>()
        val client = authenticated { request ->
            requests += request
            if (request.url.path.endsWith("/invites")) json(JSONObject().put("items", JSONArray().put(invitation())))
            else json(JSONObject().put("items", JSONArray().put(audit(2)).put(audit(1))))
        }
        assertEquals(hash, client.adminInvites(1, 2).single().id)
        assertEquals("limit=1&offset=2", requests.last().url.rawQuery)
        val entries = client.identityAudit(2, 0)
        assertEquals(listOf(2L, 1L), entries.map { it.id })
        assertFalse(entries.first().toString().contains("Private controlled reason"))
    }

    @Test fun forbiddenKeepsSessionNotFoundIsRecoverableUnauthorizedClearsAndFollowNeverSwitchesAccount() {
        var status = 403
        val client = authenticated { CommunityResponse(status) }
        assertEquals("forbidden", assertThrows(CommunityException::class.java) { client.adminInvites() }.code)
        assertNotNull(client.account())
        status = 404
        assertEquals("not_found", assertThrows(CommunityException::class.java) { client.adminInvite(hash) }.code)
        assertNotNull(client.account())
        status = 401
        assertEquals("unauthorized", assertThrows(CommunityException::class.java) { client.identityAudit() }.code)
        assertNull(client.account())
        lateinit var changed: CommunityClient
        var reads = 0
        changed = authenticated { request ->
            if (request.method == "POST") { changed.beginLogout(); CommunityResponse(204) }
            else { reads++; json(user(active = false)) }
        }
        assertEquals("stale_request", assertThrows(CommunityException::class.java) {
            changed.restrictUser(AdminUser(member, true, true, false), "reason")
        }.code)
        assertEquals(0, reads)
    }
    @Test fun actualHttpSafeInviteAccountAndIdentityAuditReceiptsReplay() {
        val loader = checkNotNull(javaClass.classLoader)
        fun fixture(name: String) = checkNotNull(loader.getResourceAsStream("community/access/$name.json")).use { it.readBytes() }
        val beforeInvite = AccessWire.invite(JSONObject(String(fixture("invite"), Charsets.UTF_8)))
        val userId = JSONObject(String(fixture("user"), Charsets.UTF_8)).getString("user_id")
        var revoked = false
        var restricted = false
        val client = authenticated { request ->
            when {
                request.url.path.endsWith("/revoke") -> { revoked = true; CommunityResponse(204) }
                request.url.path.endsWith("/restrict") -> { restricted = true; CommunityResponse(204) }
                else -> {
                    val name = when {
                        request.url.path.endsWith("/identity-audit") -> "audit"
                        request.url.path.startsWith("/v1/admin/invites/") -> if (revoked) "revoked" else "invite"
                        else -> if (restricted) "restricted" else "user"
                    }
                    CommunityResponse(200, mapOf("Content-Type" to "application/json"), fixture(name))
                }
            }
        }
        val invitation = client.adminInvite(beforeInvite.id)
        assertEquals(beforeInvite, invitation)
        assertTrue(client.revokeInvite(invitation).revoked)
        val memberBefore = client.adminUser(userId)
        assertTrue(memberBefore.active)
        assertFalse(client.restrictUser(memberBefore, "Synthetic restriction").active)
        val entries = client.identityAudit()
        assertTrue(entries.any { it.action == "restrict" && it.subject == userId })
        assertTrue(entries.any { it.action == "revoke_invite" && it.subject == invitation.id })
    }
}
