package com.example.shanji.dev.ui

import com.example.shanji.dev.community.*
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class EnrollmentControllerTest {
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }
    private val user = "a".repeat(32)
    private val email = "synthetic@example.test"
    private val password = "synthetic-private-password"
    private val invitation = "i".repeat(43)
    private val token = "t".repeat(43)
    private inner class Harness(configured: Boolean = true) {
        val worker = Queue()
        val main = Queue()
        val requests = mutableListOf<CommunityRequest>()
        var response: ((CommunityRequest) -> CommunityResponse)? = null
        var ui = EnrollmentUiState()
        val client = if (!configured) null else CommunityClient("https://community.example.test", CommunityTransport { request ->
            requests += request
            response?.invoke(request) ?: when (request.url.path) {
                "/v1/auth/register", "/v1/auth/resend-verification" -> json(JSONObject().put("user_id", user).put("verification_required", true), 202)
                "/v1/auth/verify" -> json(JSONObject().put("user_id",user))
                "/v1/auth/login" -> json(JSONObject().put("user_id",user).put("access_token","synthetic_"+"x".repeat(32)).put("token_type","Bearer").put("expires_in",3600))
                else -> error("Unexpected path")
            }
        })
        val controller = EnrollmentController(client, worker, { main.execute(it) }, { ui = it })
        fun finish() { worker.drain(); main.drain() }
        fun json(value: JSONObject, status: Int = 200) = CommunityResponse(status, mapOf("Content-Type" to "application/json"),value.toString().toByteArray())
        fun error(code: String, status: Int, field: String? = null, committed: Boolean = false) = json(JSONObject().put("error",code).also { if(field != null) it.put(field,committed) },status)
    }
    @Test fun registrationRequiresExplicitClickAndDoesNotLoginOrRetainSecrets() {
        val h=Harness();h.controller.open();h.finish();assertTrue(h.requests.isEmpty())
        h.controller.register(email,password,invitation);h.finish();assertEquals(EnrollmentStep.VERIFY,h.ui.step);assertNull(h.client!!.account())
        assertEquals(1,h.requests.size);assertFalse(h.ui.toString().contains(password));assertFalse(h.ui.toString().contains(invitation));assertFalse(h.ui.toString().contains(email))
    }
    @Test fun registeredButDeliveryFailedRoutesToCredentialRecoveryWithoutAutomaticRetry() {
        val h=Harness();h.response={h.error("verification_delivery_failed",503,"registration_committed",true)}
        h.controller.open();h.controller.register(email,password,invitation);h.finish()
        assertEquals(EnrollmentStep.RESEND,h.ui.step);assertTrue(h.ui.error!!.contains("账号已创建"));assertEquals(1,h.requests.size)
        h.finish();assertEquals(1,h.requests.size)
    }
    @Test fun unknownRegistrationDoesNotClaimFailureOrConsumeAnotherInvite() {
        val h=Harness();h.response={throw IOException("private failure must not surface")};h.controller.open();h.controller.register(email,password,invitation);h.finish()
        assertEquals(EnrollmentStep.RESEND,h.ui.step);assertTrue(h.ui.error!!.contains("可能已创建"));assertFalse(h.ui.error!!.contains("private failure"));assertEquals(1,h.requests.size)
    }
    @Test fun unavailableMailKeepsRegistrationAndStatesNoCommit() {
        val h=Harness();h.response={h.error("verification_delivery_unavailable",503,"registration_committed",false)}
        h.controller.open();h.controller.register(email,password,invitation);h.finish()
        assertEquals(EnrollmentStep.REGISTER,h.ui.step);assertTrue(h.ui.error!!.contains("未创建账号"))
    }
    @Test fun definiteRejectedRegistrationAndLocalInputErrorStayEditable() {
        for ((code,status) in listOf("invalid_request" to 400,"forbidden" to 403)) {
            val h=Harness();h.response={h.error(code,status)};h.controller.open();h.controller.register(email,password,invitation);h.finish()
            assertEquals(EnrollmentStep.REGISTER,h.ui.step);assertFalse(h.ui.error!!.contains("可能已创建"));assertEquals(1,h.requests.size)
        }
        val h=Harness();h.controller.open();h.controller.register(email,"short",invitation);h.finish()
        assertEquals(EnrollmentStep.REGISTER,h.ui.step);assertTrue(h.requests.isEmpty())
    }
    @Test fun duplicateRegistrationOffersRecoveryAndNeverAutoResends() {
        val h=Harness();h.response={h.error("conflict",409)};h.controller.open();h.controller.register(email,password,invitation);h.finish()
        assertEquals(EnrollmentStep.RESEND,h.ui.step);assertTrue(h.ui.error!!.contains("原密码"));assertEquals(1,h.requests.size)
    }
    @Test fun resendUsesFreshCredentialsWithoutInviteAndMovesToLatestToken() {
        val h=Harness();h.controller.open();h.controller.choose(EnrollmentStep.RESEND);h.controller.resend(email,password);h.finish()
        val body=JSONObject(String(h.requests.single().body!!,Charsets.UTF_8));assertEquals(setOf("email","password"),body.keys().asSequence().toSet())
        assertEquals(EnrollmentStep.VERIFY,h.ui.step);assertTrue(h.ui.message!!.contains("旧验证码已失效"));assertNull(h.client!!.account())
    }
    @Test fun resendCooldownDoesNotScheduleRetryAndAlreadyVerifiedReturnsManualLogin() {
        val h=Harness();h.response={h.json(JSONObject().put("error","verification_limited").put("retry_after",42).put("verification_committed",false),429)}
        h.controller.open();h.controller.resend(email,password);h.finish();assertTrue(h.ui.error!!.contains("42"));assertEquals(1,h.requests.size)
        h.response={h.json(JSONObject().put("user_id",user).put("verification_required",false))};h.controller.resend(email,password);h.finish()
        assertEquals(EnrollmentStep.VERIFIED,h.ui.step);assertNull(h.client!!.account());assertEquals(2,h.requests.size)
    }
    @Test fun unknownVerificationAndConsumedTokenDoNotAssertAccountUnverified() {
        val h=Harness();h.response={throw IOException("lost after verification")};h.controller.open();h.controller.verify(token);h.finish()
        assertTrue(h.ui.error!!.contains("可能已消费"));assertTrue(h.ui.error!!.contains("手动登录"))
        h.response={h.error("forbidden",403)};h.controller.verify(token);h.finish()
        assertTrue(h.ui.error!!.contains("不说明邮箱尚未验证"));assertNull(h.client!!.account());assertFalse(h.ui.toString().contains(token))
    }
    @Test fun verifiedSuccessRequiresExplicitReturnAndManualLogin() {
        val h=Harness();h.controller.open();h.controller.verify(token);h.finish()
        assertTrue(h.ui.active);assertEquals(EnrollmentStep.VERIFIED,h.ui.step);assertNull(h.client!!.account());assertEquals(1,h.requests.size)
    }
    @Test fun closingOrBackgroundBeforeDispatchPreventsEnrollmentRequest() {
        val h=Harness();h.controller.open();h.controller.register(email,password,invitation);h.controller.close();h.finish()
        assertTrue(h.requests.isEmpty());assertFalse(h.ui.active);assertEquals(EnrollmentUiState(),h.ui)
    }
    @Test fun lateResponseCannotRevivePageOrOverwriteReopenedFlow() {
        val h=Harness();h.controller.open();h.controller.register(email,password,invitation);h.worker.drain()
        h.controller.close();h.controller.open();h.controller.choose(EnrollmentStep.RESEND);h.main.drain()
        assertEquals(EnrollmentStep.RESEND,h.ui.step);assertFalse(h.ui.busy);assertNull(h.ui.message)
    }
    @Test fun pendingNewLoginCannotBeReplacedByLateEnrollmentState() {
        val h=Harness();h.controller.open();h.controller.register(email,password,invitation);h.worker.drain();h.controller.close()
        val login=h.client!!.beginLogin(email,password);h.main.drain();assertFalse(h.ui.active);login.invoke();assertNotNull(h.client.account())
    }
    @Test fun unconfiguredServiceDoesNotQueueOrSend() {
        val h=Harness(false);h.controller.open();h.controller.register(email,password,invitation);h.finish()
        assertTrue(h.requests.isEmpty());assertFalse(h.ui.busy);assertNotNull(h.ui.error)
    }
}
