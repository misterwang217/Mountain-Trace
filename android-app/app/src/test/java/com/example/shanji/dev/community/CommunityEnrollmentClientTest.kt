package com.example.shanji.dev.community

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CommunityEnrollmentClientTest {
    private val user = "a".repeat(32)
    private val email = "member@example.test"
    private val password = "synthetic-private-password"
    private val invite = "i".repeat(43)
    private val verification = "v".repeat(43)
    private fun json(status: Int, vararg fields: Pair<String, Any>): CommunityResponse = CommunityResponse(status,
        mapOf("Content-Type" to "application/json"), JSONObject().also { value -> fields.forEach { value.put(it.first, it.second) } }
            .toString().toByteArray())
    private fun success() = json(202, "user_id" to user, "verification_required" to true)
    private fun login() = json(200, "access_token" to "synthetic_" + "t".repeat(32), "token_type" to "Bearer",
        "expires_in" to 3600, "user_id" to user)

    @Test fun invitedRegistrationReturnsSafePendingAcknowledgementWithoutCreatingSession() {
        val requests = mutableListOf<CommunityRequest>()
        val client = CommunityClient("https://community.example.test", CommunityTransport { requests += it; success() })
        val result = client.register(email, password, invite)
        assertEquals(EnrollmentOutcome.REGISTERED, result.outcome)
        assertEquals(true, result.registrationCommitted)
        assertEquals(user, result.userId)
        assertNull(client.account())
        val request = requests.single()
        assertNull(request.headers["Authorization"])
        assertEquals("/v1/auth/register", request.url.path)
        val body = JSONObject(String(request.body!!, Charsets.UTF_8))
        assertEquals(setOf("email", "password", "invite"), body.keys().asSequence().toSet())
        assertEquals(invite, body.getString("invite"))
        for (sensitive in listOf(email, password, invite, verification)) {
            assertFalse(request.toString().contains(sensitive))
            assertFalse(result.toString().contains(sensitive))
        }
    }

    @Test fun verificationIsExplicitAcceptsTrimmedCodeAndNeverLogsInOrAutomaticallyRetries() {
        var response = json(200, "user_id" to user)
        val requests = mutableListOf<CommunityRequest>()
        val client = CommunityClient("https://community.example.test", CommunityTransport { requests += it; response })
        assertEquals(EnrollmentOutcome.VERIFIED, client.verifyEmail(" $verification ").outcome)
        assertEquals(verification, JSONObject(String(requests.single().body!!, Charsets.UTF_8)).getString("verification_token"))
        assertNull(client.account())
        response = json(403, "error" to "forbidden")
        assertEquals(EnrollmentOutcome.REJECTED, client.verifyEmail(verification).outcome)
        assertEquals(2, requests.size)
        assertThrows(CommunityException::class.java) { client.verifyEmail("invalid") }
        assertEquals(2, requests.size)
    }

    @Test fun registrationDeliveryUnavailableFailedAndNetworkUnknownStayDistinct() {
        var response = json(503, "error" to "verification_delivery_unavailable", "registration_committed" to false)
        var offline = false
        var requests = 0
        val client = CommunityClient("https://community.example.test", CommunityTransport {
            requests++
            if (offline) throw IOException("private $password $invite") else response
        })
        val unavailable = client.register(email, password, invite)
        assertEquals(EnrollmentOutcome.DELIVERY_UNAVAILABLE, unavailable.outcome)
        assertEquals(false, unavailable.registrationCommitted)
        response = json(503, "error" to "verification_delivery_failed", "registration_committed" to true)
        val failed = client.register(email, password, invite)
        assertEquals(EnrollmentOutcome.DELIVERY_FAILED, failed.outcome)
        assertEquals(true, failed.registrationCommitted)
        offline = true
        val unknown = client.register(email, password, invite)
        assertEquals(EnrollmentOutcome.UNKNOWN, unknown.outcome)
        assertNull(unknown.registrationCommitted)
        assertNull(unknown.userId)
        assertEquals(3, requests)
        assertFalse(unknown.toString().contains(password))
    }

    @Test fun resendHasNoInviteAndDistinguishesCooldownRotationFailureAlreadyVerifiedAndCredentialRejection() {
        var response = success()
        val requests = mutableListOf<CommunityRequest>()
        val client = CommunityClient("https://community.example.test", CommunityTransport { requests += it; response })
        assertEquals(EnrollmentOutcome.RESENT, client.resendVerification(email, password).outcome)
        val body = JSONObject(String(requests.single().body!!, Charsets.UTF_8))
        assertEquals(setOf("email", "password"), body.keys().asSequence().toSet())
        response = json(429, "error" to "verification_limited", "retry_after" to 60, "verification_committed" to false)
        val limited = client.resendVerification(email, password)
        assertEquals(EnrollmentOutcome.COOLDOWN, limited.outcome)
        assertEquals(60, limited.retryAfterSeconds)
        assertEquals(false, limited.verificationCommitted)
        response = json(503, "error" to "verification_delivery_failed", "verification_committed" to true)
        assertEquals(true, client.resendVerification(email, password).verificationCommitted)
        response = json(200, "user_id" to user, "verification_required" to false)
        assertEquals(EnrollmentOutcome.ALREADY_VERIFIED, client.resendVerification(email, password).outcome)
        response = json(401, "error" to "unauthorized", "verification_committed" to false)
        val rejected = client.resendVerification(email, password)
        assertEquals(EnrollmentOutcome.REJECTED, rejected.outcome)
        assertEquals(false, rejected.verificationCommitted)
        assertNull(client.account())
        assertEquals(5, requests.size)
    }

    @Test fun signedInCallsAreRejectedWithoutChangingExistingAccountOrSendingEnrollmentCredentials() {
        val paths = mutableListOf<String>()
        val client = CommunityClient("https://community.example.test", CommunityTransport { paths += it.url.path; login() })
        val account = client.login(email, password)
        for (call in listOf<() -> EnrollmentResult>(
            { client.register(email, password, invite) }, { client.verifyEmail(verification) }, { client.resendVerification(email, password) })) {
            assertEquals("enrollment_requires_signed_out", assertThrows(CommunityException::class.java) { call() }.code)
            assertEquals(account, client.account())
        }
        assertEquals(listOf("/v1/auth/login"), paths)
    }

    @Test fun responsesCannotCrossNewLoginOrLogoutGenerationEvenOnDeliveryFailure() {
        lateinit var client: CommunityClient
        client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path.endsWith("/login")) login() else {
                client.login(email, password)
                json(503, "error" to "verification_delivery_failed", "registration_committed" to true)
            }
        })
        assertEquals("stale_request", assertThrows(CommunityException::class.java) { client.register(email, password, invite) }.code)
        assertEquals(user, client.account()?.userId)
        lateinit var loggedOut: CommunityClient
        loggedOut = CommunityClient("https://community.example.test", CommunityTransport {
            loggedOut.beginLogout()
            success()
        })
        assertEquals("stale_request", assertThrows(CommunityException::class.java) { loggedOut.resendVerification(email, password) }.code)
        assertNull(loggedOut.account())
    }

    @Test fun malformedReceiptsNeverExposeSecretsOrInventCommittedFalse() {
        var response = success()
        val client = CommunityClient("https://community.example.test", CommunityTransport { response })
        for (invalid in listOf(json(202, "user_id" to user, "verification_required" to true, "verification_token" to verification),
            json(503, "error" to "verification_delivery_failed", "registration_committed" to "true"),
            json(400, "error" to password), json(202, "user_id" to invite, "verification_required" to true),
            CommunityResponse(202, mapOf("Content-Type" to "text/html"), password.toByteArray()))) {
            response = invalid
            val result = client.register(email, password, invite)
            assertEquals(EnrollmentOutcome.UNKNOWN, result.outcome)
            assertNull(result.registrationCommitted)
            for (secret in listOf(email, password, invite, verification)) assertFalse(result.toString().contains(secret))
        }
    }
    @Test fun actualHttpSafeEnrollmentReceiptsReplayWithoutCredentialsOrAutomaticLogin() {
        val loader = checkNotNull(javaClass.classLoader)
        fun fixture(name: String) = checkNotNull(loader.getResourceAsStream("community/enrollment/$name.json")).use { it.readBytes() }
        var name = "register"
        var status = 202
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            assertNull(request.headers["Authorization"])
            CommunityResponse(status, mapOf("Content-Type" to "application/json"), fixture(name))
        })
        val registered = client.register(email, password, invite)
        assertEquals(EnrollmentOutcome.REGISTERED, registered.outcome)
        name = "cooldown"; status = 429
        assertEquals(EnrollmentOutcome.COOLDOWN, client.resendVerification(email, password).outcome)
        name = "resend"; status = 202
        assertEquals(registered.userId, client.resendVerification(email, password).userId)
        name = "verify"; status = 200
        assertEquals(EnrollmentOutcome.VERIFIED, client.verifyEmail(verification).outcome)
        name = "verified"
        assertEquals(EnrollmentOutcome.ALREADY_VERIFIED, client.resendVerification(email, password).outcome)
        name = "delivery-failed"; status = 503
        assertEquals(EnrollmentOutcome.DELIVERY_FAILED, client.resendVerification(email, password).outcome)
        assertNull(client.account())
    }
}
