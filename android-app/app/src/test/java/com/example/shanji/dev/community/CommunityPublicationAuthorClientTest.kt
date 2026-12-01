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
class CommunityPublicationAuthorClientTest {
    private val key = "a".repeat(32)
    private val route = "b".repeat(32)
    private val version = "c".repeat(32)
    private val user = "d".repeat(32)
    private fun copy() = PublicationCopies.clean("""<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="31" lon="119"/></trkseg></trk></gpx>""".toByteArray(), 0, 0)
    private fun json(value: JSONObject, status: Int = 200) = CommunityResponse(status,
        mapOf("Content-Type" to "application/json"), value.toString().toByteArray())
    private fun login() = json(JSONObject().put("access_token", "synthetic_token_" + "x".repeat(32))
        .put("token_type", "Bearer").put("expires_in", 3600).put("user_id", user))
    private fun receipt(copy: PublicationCopy, state: String = "pending") = JSONObject().put("request_key", key)
        .put("version_id", version).put("route_id", route).put("title", "Update plan").put("sha256", copy.sha256)
        .put("policy", "gpx-whitelist-v2").put("state", state)
    private fun authenticated(transport: (CommunityRequest) -> CommunityResponse): CommunityClient =
        CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path.endsWith("/login")) login() else transport(request)
        }).also { it.login("member@example.test", "synthetic-password") }

    @Test fun optionalUpdateTargetIsSentAndBoundWhileNewPublicationOmitsIt() {
        val copy = copy()
        val requests = mutableListOf<CommunityRequest>()
        var reply = receipt(copy)
        val client = authenticated { requests += it; json(reply, 201) }
        client.submitPublication(key, "Update plan", copy)
        assertFalse(JSONObject(String(requests.last().body!!, Charsets.UTF_8)).has("route_id"))
        assertEquals(route, client.submitPublication(key, "Update plan", copy, route).routeId)
        assertEquals(route, JSONObject(String(requests.last().body!!, Charsets.UTF_8)).getString("route_id"))
        reply = receipt(copy).put("route_id", user)
        assertEquals("invalid_publication_response", assertThrows(CommunityException::class.java) {
            client.submitPublication(key, "Update plan", copy, route)
        }.code)
    }

    @Test fun lookupAndWithdrawalBindEveryImmutableFieldAndKeepActualState() {
        val copy = copy()
        val expected = PublicationWire.receipt(receipt(copy))
        var reply = receipt(copy, "withdrawn")
        val client = authenticated { json(reply) }
        assertEquals("withdrawn", client.publicationVersion(expected).state)
        assertEquals("withdrawn", client.withdrawPublication(expected, "Author request").state)
        val mutations = listOf("request_key" to "other-key", "version_id" to user, "route_id" to user,
            "title" to "Other title", "sha256" to "0".repeat(64), "policy" to "other")
        for ((field, value) in mutations) {
            reply = receipt(copy, "withdrawn").put(field, value)
            assertThrows(CommunityException::class.java) { client.publicationVersion(expected) }
            assertThrows(CommunityException::class.java) { client.withdrawPublication(expected, "Author request") }
        }
        reply = receipt(copy, "removed")
        assertEquals("removed", client.publicationVersion(expected).state)
    }

    @Test fun historicalNonHexRequestKeyCanUseExactVersionStatusAndWithdrawalWithoutUnsafePath() {
        val value = receipt(copy()).put("request_key", "legacy/key with spaces")
        val expected = PublicationWire.receipt(value)
        val paths = mutableListOf<String>()
        val client = authenticated { paths += it.url.path; json(value.put("state", "withdrawn")) }
        assertEquals(expected.requestKey, client.publicationVersion(expected).requestKey)
        assertEquals(expected.requestKey, client.withdrawPublication(expected, "Legacy author withdrawal").requestKey)
        assertEquals(listOf("/v1/publications/versions/$version", "/v1/publications/versions/$version/withdraw"), paths)
        assertEquals("invalid_publication", assertThrows(CommunityException::class.java) {
            client.publicationReceipt(expected.requestKey)
        }.code)
    }

    @Test fun invalidUpdateTargetAndWithdrawalReasonCannotSendAnyRequest() {
        var count = 0
        val local = copy()
        val expected = PublicationWire.receipt(receipt(local))
        val client = authenticated { count++; json(receipt(local)) }
        assertThrows(CommunityException::class.java) { client.submitPublication(key, "Update plan", local, "../other") }
        for (reason in listOf(" ", "x".repeat(1001))) {
            assertThrows(CommunityException::class.java) { client.withdrawPublication(expected, reason) }
        }
        assertThrows(CommunityException::class.java) { client.publicationVersion(expected.copy(versionId = "../other")) }
        assertEquals(0, count)
    }

    @Test fun lostWithdrawalResponseRequiresReadbackAndRetryKeepsSameVersionAndReason() {
        val local = copy()
        val expected = PublicationWire.receipt(receipt(local, "published"))
        var lost = true
        var actual = "published"
        val posts = mutableListOf<CommunityRequest>()
        val client = authenticated { request ->
            if (request.method == "POST") {
                posts += request
                actual = "withdrawn"
                if (lost) throw IOException("response lost")
            }
            json(receipt(local, actual))
        }
        assertEquals("network_unavailable", assertThrows(CommunityException::class.java) {
            client.withdrawPublication(expected, "Author request")
        }.code)
        assertEquals(user, client.account()?.userId)
        assertEquals("withdrawn", client.publicationVersion(expected).state)
        lost = false
        assertEquals("withdrawn", client.withdrawPublication(expected, "Author request").state)
        assertArrayEquals(posts[0].body, posts[1].body)
        assertEquals(4096, posts[0].maxRequestBytes)
    }

    @Test fun forbiddenKeepsSessionUnauthorizedClearsAndLateWithdrawCannotCrossLogout() {
        val local = copy()
        val expected = PublicationWire.receipt(receipt(local))
        var status = 403
        val client = authenticated { CommunityResponse(status) }
        assertEquals("forbidden", assertThrows(CommunityException::class.java) {
            client.withdrawPublication(expected, "Author request")
        }.code)
        assertNotNull(client.account())
        status = 401
        assertEquals("unauthorized", assertThrows(CommunityException::class.java) { client.publicationVersion(expected) }.code)
        assertNull(client.account())
        lateinit var changing: CommunityClient
        changing = authenticated { request ->
            if (request.url.path.endsWith("/withdraw")) {
                changing.beginLogout()
                json(receipt(local, "withdrawn"))
            } else CommunityResponse(204)
        }
        assertEquals("stale_request", assertThrows(CommunityException::class.java) {
            changing.withdrawPublication(expected, "Author request")
        }.code)
        assertNull(changing.account())
    }

    @Test fun actualPythonUpdateAndWithdrawalReceiptsReplayThroughExactVersionBindings() {
        val loader = checkNotNull(javaClass.classLoader)
        val updated = checkNotNull(loader.getResourceAsStream("community/author/update.json")).use { it.readBytes() }
        val withdrawn = checkNotNull(loader.getResourceAsStream("community/author/withdraw.json")).use { it.readBytes() }
        val copyBytes = checkNotNull(loader.getResourceAsStream("community/author/copy.json")).use { it.readBytes() }
        val copy = PublicationWire.copy(JSONObject(String(copyBytes, Charsets.UTF_8)))
        val expected = PublicationWire.receipt(JSONObject(String(updated, Charsets.UTF_8)))
        val client = authenticated { request ->
            val isUpdate = request.url.path == "/v1/publications" && request.method == "POST"
            CommunityResponse(if (isUpdate) 201 else 200, mapOf("Content-Type" to "application/json"),
                if (request.url.path.endsWith("/withdraw")) withdrawn else updated)
        }
        assertEquals(expected, client.submitPublication(expected.requestKey, expected.title, copy, expected.routeId))
        assertEquals(expected, client.publicationVersion(expected))
        val result = client.withdrawPublication(expected, "Author request")
        assertEquals("withdrawn", result.state)
        assertEquals(expected.copy(state = "withdrawn"), result)
    }
}
