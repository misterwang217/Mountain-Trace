package com.example.shanji.dev.ui

import com.example.shanji.dev.community.*
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AccessControllerTest {
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }
    private class Harness {
        val worker = Queue(); val main = Queue()
        val requests = mutableListOf<CommunityRequest>()
        val invites = linkedMapOf<String, JSONObject>()
        var permitted = true; var failCreate = false; var failRevoke = false; var failRestrict = false; var failRead = false
        var active = true; var loginId = "a".repeat(32)
        var hook: ((CommunityRequest) -> Unit)? = null
        private fun json(value: JSONObject, status: Int = 200) = CommunityResponse(status,
            mapOf("Content-Type" to "application/json"), value.toString().toByteArray())
        fun invite(id: String) = JSONObject().put("code_hash", id).put("remaining", 1).put("expires_at", 9000).put("revoked", false)
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            requests += request; hook?.invoke(request)
            val path = request.url.path
            when {
                path.endsWith("/login") -> json(JSONObject().put("access_token", "synthetic_" + "x".repeat(32))
                    .put("token_type", "Bearer").put("expires_in", 3600).put("user_id", loginId))
                path.endsWith("/capabilities") -> if (permitted) json(JSONObject().put("can_moderate", true)) else json(JSONObject().put("error", "forbidden"), 403)
                path == "/v1/admin/invites" && request.method == "GET" -> {
                    val offset = request.url.query.substringAfter("offset=").toInt()
                    json(JSONObject().put("items", JSONArray(invites.values.drop(offset).take(20))))
                }
                path == "/v1/admin/identity-audit" -> json(JSONObject().put("items", JSONArray()))
                path == "/v1/admin/invites" && request.method == "POST" -> {
                    val body = JSONObject(String(request.body!!, Charsets.UTF_8))
                    val code = body.getString("invite_code"); val id = InviteCodes.hash(code)
                    invites.getOrPut(id) { invite(id) }
                    if (failCreate) throw IOException("response lost")
                    json(JSONObject().put("invite_code", code), 201)
                }
                path.startsWith("/v1/admin/invites/") && path.endsWith("/revoke") -> {
                    val id = path.removePrefix("/v1/admin/invites/").removeSuffix("/revoke")
                    invites.getValue(id).put("revoked", true)
                    if (failRevoke) throw IOException("response lost")
                    CommunityResponse(204)
                }
                path.startsWith("/v1/admin/invites/") -> {
                    if (failRead) throw IOException("read failed")
                    invites[path.substringAfterLast('/')]?.let { json(it) } ?: json(JSONObject().put("error", "not_found"), 404)
                }
                path.startsWith("/v1/admin/users/") && path.endsWith("/restrict") -> {
                    active = false; if (failRestrict) throw IOException("response lost")
                    CommunityResponse(204)
                }
                path.startsWith("/v1/admin/users/") -> {
                    if (failRead) throw IOException("read failed")
                    json(JSONObject().put("user_id", path.substringAfterLast('/')).put("verified", true)
                        .put("active", active).put("is_admin", false))
                }
                else -> error("Unexpected path $path")
            }
        }).also { it.login("synthetic@example.test", "synthetic-password") }
        val controller = AccessController(client, worker, { main.execute(Runnable(it)) }, {})
        fun drain() { worker.drain(); main.drain() }
        fun open() { controller.open(); drain() }
        fun created(): String {
            open(); controller.prepareInvite(1, 3600); controller.confirm(); drain()
            return checkNotNull(controller.state.invite).id
        }
        fun mutations() = requests.filter { it.method == "POST" && !it.url.path.endsWith("/login") }
    }
    @Test fun roleDeniedClearsPrivateStateAndDoesNotRequestListsOrClearMemberLogin() {
        val h = Harness(); h.permitted = false; h.open()
        assertFalse(h.controller.state.authorized); assertNotNull(h.client.account())
        assertFalse(h.requests.any { it.url.path == "/v1/admin/invites" })
    }
    @Test fun preparedInviteRequiresExplicitSecondConfirmationAndCodeIsRedacted() {
        val h = Harness(); h.open(); h.controller.prepareInvite(2, 3600)
        val action = h.controller.state.action as AccessAction.Create
        assertTrue(h.mutations().isEmpty()); assertNull(h.controller.state.currentCode)
        assertFalse(action.toString().contains(action.code)); assertFalse(h.controller.state.toString().contains(action.code))
        h.controller.confirm(); h.drain()
        assertEquals(action.id, h.controller.state.invite?.id)
        assertEquals(action.code, h.controller.state.currentCode?.reveal())
        assertFalse(h.controller.state.currentCode.toString().contains(action.code)); assertEquals(1, h.mutations().size)
    }
    @Test fun unknownCreationQueriesOriginalHashWithoutAnotherCreation() {
        val h = Harness(); h.open(); h.controller.prepareInvite(1, 3600)
        val action = h.controller.state.action as AccessAction.Create
        h.failCreate = true; h.controller.confirm(); h.drain()
        assertTrue(h.controller.state.uncertain); assertNull(h.controller.state.currentCode)
        h.controller.prepareInvite(2, 5000); assertSame(action, h.controller.state.action)
        h.controller.queryAction(); h.drain()
        assertEquals(action.code, h.controller.state.currentCode?.reveal()); assertFalse(h.controller.state.uncertain)
        assertEquals(1, h.mutations().size)
    }
    @Test fun retryKeepsSameCodeAndParametersInsteadOfCreatingAnotherInvite() {
        val h = Harness(); h.open(); h.controller.prepareInvite(1, 3600); h.failCreate = true
        h.controller.confirm(); h.drain(); h.failCreate = false; h.controller.confirm(); h.drain()
        assertEquals(1, h.invites.size); assertArrayEquals(h.mutations()[0].body, h.mutations()[1].body)
    }
    @Test fun selectingAnotherInviteImmediatelyDiscardsPriorCode() {
        val h = Harness(); h.created(); assertNotNull(h.controller.state.currentCode)
        val other = "f".repeat(64); h.invites[other] = h.invite(other)
        h.controller.openInvite(other); assertNull(h.controller.state.currentCode); h.drain()
        assertEquals(other, h.controller.state.invite?.id); assertNull(h.controller.state.currentCode)
    }
    @Test fun revokeNeedsConfirmationAndLostReplySettlesOnlyFromExactState() {
        val h = Harness(); val id = h.created(); val before = h.mutations().size
        h.controller.selectRevoke(); assertEquals(before, h.mutations().size)
        h.failRevoke = true; h.controller.confirm(); h.drain(); assertTrue(h.controller.state.uncertain)
        h.controller.queryAction(); h.drain()
        assertEquals(id, h.controller.state.invite?.id); assertTrue(h.controller.state.invite!!.revoked)
        assertNull(h.controller.state.action); assertFalse(h.controller.state.uncertain)
    }
    @Test fun userMustBeReadAndSelfCannotBeRestrictedAndReasonIsRequired() {
        val h = Harness(); h.open(); h.controller.selectRestriction("reason"); assertNull(h.controller.state.action)
        h.controller.lookupUser("a".repeat(32)); h.drain(); h.controller.selectRestriction("reason")
        assertNull(h.controller.state.action); assertTrue(h.mutations().isEmpty())
        h.controller.lookupUser("b".repeat(32)); h.drain(); h.controller.selectRestriction(" ")
        assertNull(h.controller.state.action); h.controller.selectRestriction("Synthetic reason")
        assertTrue(h.mutations().isEmpty()); h.controller.confirm(); h.drain()
        assertFalse(h.controller.state.user!!.active); assertNull(h.controller.state.action)
    }
    @Test fun unknownRestrictionRetainsTargetThenReadsCurrentInactiveState() {
        val h = Harness(); h.open(); h.controller.lookupUser("b".repeat(32)); h.drain()
        h.controller.selectRestriction("private restriction reason"); val selected = h.controller.state.action
        h.failRestrict = true; h.controller.confirm(); h.drain()
        assertTrue(h.controller.state.uncertain); h.controller.lookupUser("c".repeat(32)); assertSame(selected, h.controller.state.action)
        h.controller.queryAction(); h.drain()
        assertFalse(h.controller.state.user!!.active); assertNull(h.controller.state.action)
        assertFalse(h.controller.state.message.orEmpty().contains("操作成功"))
    }
    @Test fun failedInviteRefreshKeepsPriorReceiptAndDoesNotClaimLatest() {
        val h = Harness(); val id = h.created(); val receipt = h.controller.state.invite
        h.failRead = true; h.controller.openInvite(id); h.drain()
        assertEquals(receipt, h.controller.state.invite); assertNull(h.controller.state.message)
        assertTrue(h.controller.state.error.orEmpty().contains("不是最新"))
    }
    @Test fun closeBeforeQueuedMutationPreventsPostAndClearsSecretAndDraft() {
        val h = Harness(); h.open(); h.controller.prepareInvite(1, 3600); h.controller.confirm()
        h.controller.close(); h.drain()
        assertTrue(h.mutations().isEmpty()); assertNull(h.controller.state.action); assertNull(h.controller.state.currentCode)
        assertFalse(h.controller.state.active)
    }
    @Test fun lateAccountReadCannotPopulateReplacementAccountPage() {
        val h = Harness(); h.open()
        h.hook = { request -> if (request.url.path.startsWith("/v1/admin/users/")) {
            h.hook = null; h.loginId = "c".repeat(32); h.client.login("another@example.test", "synthetic-password")
        } }
        h.controller.lookupUser("b".repeat(32)); h.drain()
        assertNull(h.controller.state.user); assertTrue(h.controller.state.invites.isEmpty())
        assertNull(h.controller.state.currentCode); assertFalse(h.controller.state.authorized)
    }
}
