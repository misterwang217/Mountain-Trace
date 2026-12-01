package com.example.shanji.dev.community

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CommunityDistributionClientTest {
    private val route = "a".repeat(32)
    private val version = "b".repeat(32)
    private val hash = "c".repeat(64)
    @Test fun exactProvenanceAndAllowedStatesOnly() {
        var state = "published"
        var actualHash = hash
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            val value = if (request.url.path == "/v1/auth/login") JSONObject()
                .put("access_token", "synthetic_" + "x".repeat(32)).put("token_type", "Bearer")
                .put("expires_in", 3600).put("user_id", "d".repeat(32))
            else {
                assertEquals("/v1/versions/$version/distribution-status", request.url.path)
                assertNull(request.body)
                assertNotNull(request.headers["Authorization"])
                JSONObject().put("route_id", route).put("version_id", version)
                    .put("sha256", actualHash).put("state", state)
            }
            CommunityResponse(200, mapOf("Content-Type" to "application/json"), value.toString().toByteArray())
        })
        client.login("member@example.test", "synthetic-password")
        for (allowed in listOf("published", "withdrawn", "removed")) {
            state = allowed
            assertEquals(allowed, client.distributionStatus(route, version, hash))
        }
        for (bad in listOf("pending", "rejected", "safe")) {
            state = bad
            assertTrue(runCatching { client.distributionStatus(route, version, hash) }.isFailure)
        }
        state = "published"; actualHash = "e".repeat(64)
        assertTrue(runCatching { client.distributionStatus(route, version, hash) }.isFailure)
    }
}
