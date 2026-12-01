package com.example.shanji.dev.community

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CommunityPublicationClientTest {
    private val key = "a".repeat(32)
    private val user = "b".repeat(32)
    private val version = "c".repeat(32)
    private val route = "d".repeat(32)
    private fun json(value: JSONObject, status: Int = 200) = CommunityResponse(status,
        mapOf("Content-Type" to "application/json"), value.toString().toByteArray())
    private fun login() = json(JSONObject().put("access_token", "synthetic_" + "x".repeat(32))
        .put("token_type", "Bearer").put("expires_in", 3600).put("user_id", user))
    private fun copy() = PublicationCopies.clean("""<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="31" lon="119"/></trkseg></trk></gpx>""".toByteArray(), 0, 0)
    private fun preview(copy: PublicationCopy) = JSONObject().put("gpx_base64", Base64.getEncoder().encodeToString(copy.content))
        .put("sha256", copy.sha256).put("policy", "gpx-whitelist-v2").put("point_count", copy.pointCount)
        .put("segment_count", copy.segmentCount)
    private fun receipt(copy: PublicationCopy, state: String = "pending") = JSONObject().put("request_key", key)
        .put("version_id", version).put("route_id", route).put("title", "Public plan").put("sha256", copy.sha256)
        .put("policy", "gpx-whitelist-v2").put("state", state)

    @Test fun previewThenSubmissionUsesExactServerCopyAndBindsAllReceiptIdentityFields() {
        val local = copy()
        val requests = mutableListOf<CommunityRequest>()
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            requests += request
            when (request.url.path) {
                "/v1/auth/login" -> login()
                "/v1/publications/preview" -> json(preview(local))
                "/v1/publications" -> json(receipt(local, "published"), 201)
                else -> error("unexpected path")
            }
        })
        client.login("member@example.test", "synthetic-password")
        val final = client.preparePublication(local)
        assertArrayEquals(local.content, final.content)
        assertEquals("published", client.submitPublication(key, "Public plan", final).state)
        requests.filter { it.url.path.startsWith("/v1/publications") }.forEach {
            assertEquals(PublicationWire.MAX_REQUEST_BYTES, it.maxRequestBytes)
            assertTrue(it.body!!.size <= it.maxRequestBytes)
            assertNotNull(it.headers["Authorization"])
        }
        val sent = JSONObject(String(requests.last().body!!, Charsets.UTF_8))
        assertArrayEquals(final.content, Base64.getDecoder().decode(sent.getString("gpx_base64")))
        assertEquals(final.sha256, sent.getString("expected_sha256"))
        assertEquals(key, sent.getString("request_key"))
    }

    @Test fun previewRejectsHashPolicyCountsAndMaliciousNonWhitelistedGeometry() {
        val local = copy()
        var value = preview(local)
        val client = CommunityClient("https://community.example.test", CommunityTransport {
            if (it.url.path.endsWith("/login")) login() else json(value)
        })
        client.login("member@example.test", "synthetic-password")
        for (invalid in listOf(preview(local).put("sha256", "0".repeat(64)),
            preview(local).put("policy", "other"), preview(local).put("point_count", 999),
            preview(local).put("segment_count", 999), preview(local).put("gpx_base64", "bad!"))) {
            value = invalid
            assertThrows(CommunityException::class.java) { client.preparePublication(local) }
        }
    }

    @Test fun submitAndLookupRejectMismatchedReceiptsButOwnerListKeepsLegacyRequestKeys() {
        val local = copy()
        var value = receipt(local)
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path.endsWith("/login")) login()
            else if (request.url.rawQuery != null) json(JSONObject().put("items", org.json.JSONArray().put(value)))
            else json(value, if (request.method == "POST") 201 else 200)
        })
        client.login("member@example.test", "synthetic-password")
        for (invalid in listOf(receipt(local).put("request_key", user), receipt(local).put("title", "Changed"),
            receipt(local).put("sha256", "0".repeat(64)), receipt(local).put("policy", "other"),
            receipt(local).put("state", "ready"), receipt(local).put("version_id", "not-an-id"))) {
            value = invalid
            assertThrows(CommunityException::class.java) { client.submitPublication(key, "Public plan", local) }
        }
        value = receipt(local, "removed")
        assertEquals("removed", client.publicationReceipt(key, "Public plan", local.sha256).state)
        value = receipt(local).put("request_key", "legacy/request-1")
        assertEquals("legacy/request-1", client.publications().single().requestKey)
        assertThrows(CommunityException::class.java) { client.publicationReceipt("legacy/request-1") }
    }

    @Test fun logoutWhilePublicationPostIsInFlightPreventsLateReceiptFromCrossingSession() {
        val local = copy()
        lateinit var client: CommunityClient
        client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            when (request.url.path) {
                "/v1/auth/login" -> login()
                "/v1/auth/logout" -> CommunityResponse(204)
                else -> { client.logout(); json(receipt(local), 201) }
            }
        })
        client.login("member@example.test", "synthetic-password")
        assertEquals("stale_request", assertThrows(CommunityException::class.java) {
            client.submitPublication(key, "Public plan", local)
        }.code)
        assertNull(client.account())
    }

    @Test fun actualPythonHttpPreviewAndReceiptReplayAgreeWithAndroidCanonicalBytes() {
        val loader = checkNotNull(javaClass.classLoader)
        val previewBytes = checkNotNull(loader.getResourceAsStream("community/publication/preview.json")).use { it.readBytes() }
        val receiptBytes = checkNotNull(loader.getResourceAsStream("community/publication/receipt.json")).use { it.readBytes() }
        val expected = JSONObject(String(receiptBytes, Charsets.UTF_8))
        val server = JSONObject(String(previewBytes, Charsets.UTF_8))
        val local = PublicationCopies.verifiedServerCopy(Base64.getDecoder().decode(server.getString("gpx_base64")), server.getString("sha256"))
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path.endsWith("/login")) login() else CommunityResponse(
                if (request.url.path.endsWith("/preview")) 200 else 201, mapOf("Content-Type" to "application/json"),
                if (request.url.path.endsWith("/preview")) previewBytes else receiptBytes)
        })
        client.login("member@example.test", "synthetic-password")
        val final = client.preparePublication(local)
        val result = client.submitPublication(expected.getString("request_key"), expected.getString("title"), final)
        assertEquals(expected.getString("sha256"), final.sha256)
        assertEquals(expected.getString("version_id"), result.versionId)
        assertEquals(expected.getString("state"), result.state)
    }
}
