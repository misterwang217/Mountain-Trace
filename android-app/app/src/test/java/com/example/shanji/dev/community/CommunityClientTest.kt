package com.example.shanji.dev.community

import com.example.shanji.dev.domain.track.sha256
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CommunityClientTest {
    private val a = "a".repeat(32)
    private val b = "b".repeat(32)
    private val route = "c".repeat(32)
    private val version = "d".repeat(32)
    private val token = "synthetic_token_" + "x".repeat(32)
    private val password = "synthetic-password"
    private val bytes = "<gpx version=\"1.1\"><trk><trkseg><trkpt lat=\"30\" lon=\"118\"/><trkpt lat=\"31\" lon=\"119\"/></trkseg></trk></gpx>".toByteArray()
    private fun json(body: String, status: Int = 200) = CommunityResponse(status, mapOf("Content-Type" to "application/json"), body.toByteArray())
    private fun login(user: String = a) = json("""{"access_token":"$token","token_type":"Bearer","expires_in":3600,"user_id":"$user"}""")
    private fun item() = """{"version_id":"$version","route_id":"$route","title":"Synthetic","sha256":"${sha256(bytes)}","policy":"gpx-whitelist-v2","state":"published","point_count":2,"segment_count":1,"bounds":[30,118,31,119],"profile":[[[30,118,null],[31,119,200]]]}"""
    private fun gpx(payload: ByteArray = bytes, extra: Map<String, String> = emptyMap()) = CommunityResponse(200,
        mapOf("Content-Type" to "application/gpx+xml", "X-Route-Id" to route, "X-Version-Id" to version,
            "X-Content-SHA256" to sha256(bytes)) + extra, payload)
    private fun initial(request: CommunityRequest): CommunityResponse = when (request.url.path) {
        "/v1/auth/login" -> login()
        "/v1/auth/logout" -> CommunityResponse(204)
        "/v1/routes" -> json("""{"items":[${item()}]}""")
        "/v1/versions/$version/preview" -> json(item())
        "/v1/versions/$version/gpx" -> gpx()
        "/v1/auth/me" -> json("""{"user_id":"$a"}""")
        else -> throw AssertionError(request.url.path)
    }
    private fun code(expected: String, action: () -> Unit) {
        assertEquals(expected, assertThrows(CommunityException::class.java, action).code)
    }

    @Test fun controllerLogsInListsPreviewsChecksDownloadAndScopesAuthorizationToHeader() {
        val requests = mutableListOf<CommunityRequest>()
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            requests += request
            initial(request)
        })
        assertNull(client.account())
        assertEquals(a, client.login("member@example.test", password).userId)
        assertEquals(a, client.me().userId)
        val selected = client.discover().single()
        assertEquals(selected, client.preview(version))
        val download = client.download(selected)
        assertArrayEquals(bytes, client.withCurrentDownload(download) { download.gpxBytes })
        assertEquals(route, download.routeId)
        assertNull(selected.profile[0][0].elevationM)
        assertEquals("limit=20&offset=0", requests.single { it.url.path == "/v1/routes" }.url.rawQuery)
        requests.drop(1).forEach {
            assertEquals("Bearer $token", it.headers["Authorization"])
            assertFalse(it.url.toString().contains(token))
            assertFalse(it.toString().contains(token))
            assertFalse(it.toString().contains(password))
        }
        assertFalse(requests.first().toString().contains(password))
        val mutableCopy = download.gpxBytes
        mutableCopy[0] = 0
        assertArrayEquals(bytes, download.gpxBytes)
        assertFalse(download.toString().contains(token))
    }

    @Test fun invalidBaseAndPathInputsNeverReachTransport() {
        var requests = 0
        val transport = CommunityTransport { requests++; login() }
        for (base in listOf("http://community.example.test", "https://user:pw@community.example.test",
            "https://community.example.test/prefix", "https://community.example.test?token=secret", "https://community.example.test#fragment")) {
            code("invalid_base_url") { CommunityClient(base, transport) }
        }
        val client = CommunityClient("https://community.example.test/", transport)
        code("identity_mismatch") { client.preview("../secret") }
        code("invalid_page") { client.discover(0) }
        code("unauthorized") { client.me() }
        assertEquals(0, requests)
    }

    @Test fun unauthorizedClearsButForbiddenAndNetworkFailurePreserveUnexpiredAccount() {
        var reply: CommunityResponse? = null
        var offline = false
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path == "/v1/auth/login") login()
            else if (offline) throw IOException("sensitive $token")
            else reply ?: initial(request)
        })
        client.login("member@example.test", password)
        reply = json("""{"error":"forbidden"}""", 403)
        code("forbidden") { client.me() }
        assertEquals(a, client.account()?.userId)
        offline = true
        code("network_unavailable") { client.me() }
        assertEquals(a, client.account()?.userId)
        offline = false
        reply = CommunityResponse(401, body = ByteArray(CommunityClient.JSON_MAX_BYTES + 1))
        code("unauthorized") { client.me() }
        assertNull(client.account())
    }

    @Test fun expiryAndOfflineLogoutInvalidateDownloadsWithoutTouchingOtherStores() {
        val now = AtomicLong(10)
        var offline = false
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (offline) throw IOException("offline") else initial(request)
        }, now::get)
        client.login("member@example.test", password)
        val downloaded = client.download(client.discover().single())
        now.addAndGet(3_600_000)
        assertNull(client.account())
        code("stale_request") { client.withCurrentDownload(downloaded) { fail("must not consume") } }
        client.login("member@example.test", password)
        offline = true
        code("network_unavailable") { client.logout() }
        assertNull(client.account())
    }

    @Test fun lateLoginCannotRestoreLoggedOutSession() {
        lateinit var client: CommunityClient
        client = CommunityClient("https://community.example.test", CommunityTransport {
            client.logout()
            login()
        })
        code("stale_request") { client.login("member@example.test", password) }
        assertNull(client.account())
    }

    @Test fun oldUnauthorizedCannotClearNewAccountAndOldDownloadCannotBeConsumed() {
        lateinit var client: CommunityClient
        var switchOnMe = false
        var secondLogin = false
        client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            when {
                request.url.path == "/v1/auth/login" -> login(if (secondLogin) b else a)
                request.url.path == "/v1/auth/me" && switchOnMe -> {
                    secondLogin = true
                    client.login("second@example.test", password)
                    CommunityResponse(401)
                }
                else -> initial(request)
            }
        })
        client.login("member@example.test", password)
        val downloaded = client.download(client.discover().single())
        switchOnMe = true
        code("stale_request") { client.me() }
        assertEquals(b, client.account()?.userId)
        code("stale_request") { client.withCurrentDownload(downloaded) { fail("must not consume") } }
    }

    @Test fun logoutDuringDownloadRejectsLatePayloadAndAnotherClientCannotConsumeIt() {
        lateinit var client: CommunityClient
        var logoutDuringFetch = false
        client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (logoutDuringFetch && request.url.path.endsWith("/gpx")) client.logout()
            initial(request)
        })
        client.login("member@example.test", password)
        val selected = client.discover().single()
        val downloaded = client.download(selected)
        val other = CommunityClient("https://community.example.test", CommunityTransport(::initial))
        other.login("member@example.test", password)
        code("stale_request") { other.withCurrentDownload(downloaded) { fail("must not consume") } }
        logoutDuringFetch = true
        code("stale_request") { client.download(selected) }
        assertNull(client.account())
    }

    @Test fun hashIdentityContentTypeRedirectAndResponseSizeFailuresNeverProduceDownload() {
        var response = gpx()
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path.endsWith("/gpx")) response else initial(request)
        })
        client.login("member@example.test", password)
        val selected = client.discover().single()
        for (wrong in listOf(gpx(bytes + byteArrayOf(0)), gpx(extra = mapOf("X-Version-Id" to b)),
            gpx(extra = mapOf("X-Route-Id" to b)), gpx(extra = mapOf("X-Content-SHA256" to "0".repeat(64))),
            gpx(extra = mapOf("Content-Type" to "text/plain")), CommunityResponse(302),
            gpx(ByteArray(CommunityClient.GPX_MAX_BYTES + 1)))) {
            response = wrong
            assertThrows(CommunityException::class.java) { client.download(selected) }
            assertEquals(a, client.account()?.userId)
        }
    }

    @Test fun previewProfileValidationAndErrorTextCannotExposeCredentials() {
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path == "/v1/auth/login") login()
            else if (request.url.path == "/v1/routes") json("""{"items":[${item().replace("\"point_count\":2", "\"point_count\":3")}]}""")
            else json("""{"error":"$token $password"}""", 403)
        })
        client.login("member@example.test", password)
        code("invalid_preview") { client.discover() }
        val error = assertThrows(CommunityException::class.java) { client.me() }
        assertFalse(error.toString().contains(token))
        assertFalse(error.toString().contains(password))
        assertNull(error.cause)
    }

    @Test fun localConsumeAndLogoutAreSerializedOnSameSessionLock() {
        val consumed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loggedOut = CountDownLatch(1)
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path.endsWith("/logout")) loggedOut.countDown()
            initial(request)
        })
        client.login("member@example.test", password)
        val downloaded = client.download(client.discover().single())
        val pool = Executors.newFixedThreadPool(2)
        try {
            val commit = pool.submit<Boolean> { client.withCurrentDownload(downloaded) {
                consumed.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                true
            } }
            assertTrue(consumed.await(10, TimeUnit.SECONDS))
            val logout = pool.submit { client.logout() }
            assertFalse(loggedOut.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(commit.get(10, TimeUnit.SECONDS))
            logout.get(10, TimeUnit.SECONDS)
            assertNull(client.account())
        } finally { release.countDown(); pool.shutdownNow() }
    }
}
