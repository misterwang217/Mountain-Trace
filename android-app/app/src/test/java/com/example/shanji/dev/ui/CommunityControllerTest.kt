package com.example.shanji.dev.ui

import com.example.shanji.dev.community.*
import com.example.shanji.dev.domain.track.sha256
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CommunityControllerTest {
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun next() { tasks.removeFirst().run() }
        fun drain() { while (tasks.isNotEmpty()) next() }
    }
    private val user = "a".repeat(32)
    private val route = "b".repeat(32)
    private val version = "c".repeat(32)
    private val secondVersion = "d".repeat(32)
    private val password = "synthetic-password-only"
    private val token = "synthetic_token_" + "t".repeat(32)
    private val bytes = "<gpx version=\"1.1\"><trk><trkseg><trkpt lat=\"30\" lon=\"118\"/><trkpt lat=\"31\" lon=\"119\"/></trkseg></trk></gpx>".toByteArray()
    private fun json(body: String, status: Int = 200) = CommunityResponse(status,
        mapOf("Content-Type" to "application/json"), body.toByteArray())
    private fun item(id: String = version) = """{"version_id":"$id","route_id":"$route","title":"Public plan","sha256":"${sha256(bytes)}","policy":"gpx-whitelist-v2","state":"published","point_count":2,"segment_count":1,"bounds":[30,118,31,119],"profile":[[[30,118,null],[31,119,200]]]}"""

    private inner class Harness(configured: Boolean = true) {
        val worker = Queue()
        val posted = Queue()
        val requests = mutableListOf<CommunityRequest>()
        val saved = mutableListOf<VerifiedCommunityDownload>()
        val now = AtomicLong(0)
        var onRequest: ((CommunityRequest) -> CommunityResponse?)? = null
        var ui = CommunityUiState(configured = configured)
        val client = if (!configured) null else CommunityClient("https://community.example.test", CommunityTransport { request ->
            requests += request
            onRequest?.invoke(request) ?: when (request.url.path) {
                "/v1/auth/login" -> json("""{"access_token":"$token","token_type":"Bearer","expires_in":3600,"user_id":"$user"}""")
                "/v1/auth/logout" -> CommunityResponse(204)
                "/v1/auth/me" -> json("""{"user_id":"$user"}""")
                "/v1/routes" -> json(when (request.url.query.substringAfter("offset=")) {
                    "0" -> """{"items":[${item()}]}"""
                    "1" -> """{"items":[${item(secondVersion)}]}"""
                    else -> """{"items":[]}"""
                })
                "/v1/versions/$version/preview" -> json(item())
                "/v1/versions/$secondVersion/preview" -> json(item(secondVersion))
                "/v1/versions/$version/gpx" -> CommunityResponse(200, mapOf("Content-Type" to "application/gpx+xml",
                    "X-Route-Id" to route, "X-Version-Id" to version, "X-Content-SHA256" to sha256(bytes)), bytes)
                else -> throw AssertionError(request.url.path)
            }
        }, now::get)
        val controller = CommunityController(client, { saved += it }, worker, { posted.execute(it) }, { ui = it })
        fun finish() { worker.drain(); posted.drain() }
        fun login() { controller.setVisible(true); controller.login("member@example.test", password); finish() }
        fun select() { controller.openPreview(version); finish() }
    }

    @Test fun unconfiguredPageNeverSchedulesNetworkOrPersistence() {
        val h = Harness(false)
        h.controller.setVisible(true)
        h.controller.login("member@example.test", password)
        h.controller.refresh(); h.controller.loadMore(); h.controller.openPreview(version); h.controller.downloadSelected()
        assertFalse(h.ui.configured)
        assertTrue(h.ui.visible)
        assertFalse(h.ui.busy)
        assertTrue(h.worker.tasks.isEmpty())
        assertTrue(h.saved.isEmpty())
    }

    @Test fun loginPagePreviewAndExplicitSaveUseExactVersionWithoutPersistingCredentials() {
        val h = Harness()
        h.login()
        assertEquals(user, h.ui.account?.userId)
        assertEquals(version, h.ui.items.single().versionId)
        assertTrue(h.ui.canLoadMore)
        assertTrue(h.saved.isEmpty())
        h.select()
        assertEquals(version, h.ui.selectedPreview?.versionId)
        assertTrue(h.saved.isEmpty())
        h.controller.downloadSelected(); h.finish()
        assertEquals(version, h.saved.single().versionId)
        assertEquals(1L, h.ui.savedRoutesRevision)
        assertTrue(h.ui.message.orEmpty().contains("已保存"))
        assertFalse(h.ui.toString().contains(password))
        assertFalse(h.ui.toString().contains(token))
        h.controller.backToList()
        assertNull(h.ui.selectedPreview)
        assertEquals(1, h.ui.items.size)
    }

    @Test fun paginationUsesOneItemPagesAndStopsAfterEmptyPage() {
        val h = Harness(); h.login()
        h.controller.loadMore(); h.finish()
        assertEquals(listOf(version, secondVersion), h.ui.items.map { it.versionId })
        h.controller.loadMore(); h.finish()
        assertFalse(h.ui.canLoadMore)
        assertEquals(listOf("limit=1&offset=0", "limit=1&offset=1", "limit=1&offset=2"),
            h.requests.filter { it.url.path == "/v1/routes" }.map { it.url.query })
    }

    @Test fun forbiddenKeepsAccountButUnauthorizedClearsPageAndSession() {
        val h = Harness(); h.login()
        var status = 403
        h.onRequest = { if (it.url.path.endsWith("/preview")) json("""{"error":"forbidden"}""", status) else null }
        h.controller.openPreview(version); h.finish()
        assertEquals(user, h.ui.account?.userId)
        assertEquals(1, h.ui.items.size)
        assertNotNull(h.ui.error)
        status = 401
        h.controller.openPreview(version); h.finish()
        assertNull(h.ui.account)
        assertNull(h.client?.account())
        assertTrue(h.ui.items.isEmpty())
        assertNull(h.ui.selectedPreview)
    }

    @Test fun leavingBeforeQueuedLoginDoesNotPerformLoginOrRestoreSession() {
        val h = Harness()
        h.controller.setVisible(true)
        h.controller.login("member@example.test", password)
        h.controller.setVisible(false)
        h.finish()
        assertTrue(h.requests.isEmpty())
        assertNull(h.client?.account())
        assertFalse(h.ui.visible)
        assertFalse(h.ui.busy)
        h.controller.setVisible(true)
        assertTrue(h.worker.tasks.isEmpty())
    }

    @Test fun leavingAfterLoginNetworkBeforePostedCompletionRevokesPendingLogin() {
        val h = Harness()
        h.controller.setVisible(true)
        h.controller.login("member@example.test", password)
        h.worker.next()
        assertNotNull(h.client?.account())
        h.controller.setVisible(false)
        assertNull(h.client?.account())
        h.controller.setVisible(true)
        h.finish()
        assertNull(h.ui.account)
        assertTrue(h.ui.items.isEmpty())
        assertTrue(h.requests.any { it.url.path.endsWith("/logout") })
    }

    @Test fun leavingDuringDownloadPreventsLateLocalImportAndClearsOldPreview() {
        val h = Harness(); h.login(); h.select()
        h.onRequest = { request ->
            if (request.url.path.endsWith("/gpx")) h.controller.setVisible(false)
            null
        }
        h.controller.downloadSelected(); h.finish()
        assertTrue(h.saved.isEmpty())
        assertEquals(0L, h.ui.savedRoutesRevision)
        assertTrue(h.ui.items.isEmpty())
        assertNull(h.ui.selectedPreview)
        assertNull(h.ui.error)
        assertNotNull(h.client?.account())
    }

    @Test fun saveCommittedBeforeLeavingRemainsSavedAndStaleMessageDoesNotReturn() {
        val h = Harness(); h.login(); h.select()
        h.controller.downloadSelected()
        h.worker.next()
        assertEquals(1, h.saved.size)
        h.controller.setVisible(false)
        h.posted.drain()
        assertEquals(1L, h.ui.savedRoutesRevision)
        assertNull(h.ui.message)
        assertEquals(1, h.saved.size)
    }

    @Test fun immediateLogoutIsNotQueuedBehindPendingDownloadAndRemoteFailureStaysLocalLogout() {
        val h = Harness(); h.login(); h.select()
        h.controller.downloadSelected()
        h.onRequest = { if (it.url.path.endsWith("/logout")) throw IOException("private $token") else null }
        h.controller.logout()
        assertNull(h.client?.account())
        assertNull(h.ui.account)
        assertTrue(h.ui.items.isEmpty())
        h.finish()
        assertTrue(h.saved.isEmpty())
        assertTrue(h.ui.message.orEmpty().contains("远端"))
        assertFalse(h.ui.message.orEmpty().contains(token))
    }

    @Test fun stopResumeValidatesRetainedSessionAndExpiryNeverRestoresOldItems() {
        val h = Harness(); h.login(); h.select()
        h.controller.setVisible(false)
        assertNotNull(h.client?.account())
        assertNull(h.ui.selectedPreview)
        h.controller.setVisible(true); h.finish()
        assertEquals("/v1/auth/me", h.requests[h.requests.lastIndex - 1].url.path)
        assertEquals(1, h.ui.items.size)
        assertNull(h.ui.selectedPreview)
        h.controller.setVisible(false)
        h.now.addAndGet(3_600_000)
        h.controller.setVisible(true)
        assertNull(h.ui.account)
        assertTrue(h.ui.items.isEmpty())
        assertTrue(h.worker.tasks.isEmpty())
    }

    @Test fun auxiliarySessionSyncCannotAdoptPendingLoginBeforeItsOwnedUiCompletion() {
        val h = Harness()
        h.controller.setVisible(true)
        h.controller.login("member@example.test", password)
        h.worker.next()
        assertNotNull(h.client?.account())
        h.controller.syncSession()
        assertNull(h.ui.account)
        assertTrue(h.ui.busy)
        h.controller.setVisible(false)
        h.controller.syncSession()
        h.finish()
        assertNull(h.client?.account())
        assertNull(h.ui.account)
        assertFalse(h.ui.visible)
    }
}
