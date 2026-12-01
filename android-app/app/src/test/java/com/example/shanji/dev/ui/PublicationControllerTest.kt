package com.example.shanji.dev.ui

import com.example.shanji.dev.community.*
import com.example.shanji.dev.data.PersonalRouteRow
import com.example.shanji.dev.domain.track.sha256
import java.io.IOException
import java.util.ArrayDeque
import java.util.Base64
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
class PublicationControllerTest {
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }
    private val source = ("<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"1.1\"><metadata><name>private</name></metadata><trk><trkseg>" +
        (0..5).joinToString("") { "<trkpt lat=\"${30.0 + it * .001}\" lon=\"${118.0 + it * .001}\"><ele>100</ele><time>2026-10-01T00:00:0${it}Z</time></trkpt>" } +
        "</trkseg></trk></gpx>").toByteArray()

    private inner class Harness {
        val worker = Queue()
        val posted = Queue()
        var row: PersonalRouteRow? = PersonalRouteRow("00000000-0000-0000-0000-000000000001", "Private plan", 1,
            source.copyOf(), sha256(source), 1, 1)
        var failSubmit = false
        var failWithdrawAfterCommit = false
        var failWithdrawBeforeCommit = false
        var failList = false
        var failVersionRead = false
        var loginUserId = "a".repeat(32)
        var hook: ((CommunityRequest) -> Unit)? = null
        val requests = mutableListOf<CommunityRequest>()
        val receipts = linkedMapOf<String, JSONObject>()
        var state = PublicationUiState()
        private fun json(value: JSONObject, status: Int = 200) = CommunityResponse(status,
            mapOf("Content-Type" to "application/json"), value.toString().toByteArray())
        val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
            requests += request
            hook?.invoke(request)
            when {
                request.url.path.endsWith("/login") -> json(JSONObject().put("access_token", "synthetic_" + "x".repeat(32))
                    .put("token_type", "Bearer").put("expires_in", 3600).put("user_id", loginUserId))
                request.url.path.endsWith("/logout") -> CommunityResponse(204)
                request.url.path == "/v1/publications" && request.method == "GET" -> {
                    if (failList) throw IOException("list unavailable")
                    val args = request.url.query.split("&").associate { it.substringBefore("=") to it.substringAfter("=").toInt() }
                    json(JSONObject().put("items", JSONArray(receipts.values.toList().drop(args.getValue("offset")).take(args.getValue("limit")))))
                }
                request.url.path == "/v1/publications/preview" -> {
                    val body = JSONObject(String(request.body!!, Charsets.UTF_8))
                    val bytes = Base64.getDecoder().decode(body.getString("gpx_base64"))
                    val copy = PublicationCopies.verifiedServerCopy(bytes, sha256(bytes))
                    json(JSONObject().put("gpx_base64", Base64.getEncoder().encodeToString(copy.content))
                        .put("sha256", copy.sha256).put("policy", "gpx-whitelist-v2")
                        .put("point_count", copy.pointCount).put("segment_count", copy.segmentCount))
                }
                request.url.path == "/v1/publications" && request.method == "POST" -> {
                    val body = JSONObject(String(request.body!!, Charsets.UTF_8))
                    val key = body.getString("request_key")
                    val receipt = receipts.getOrPut(key) { JSONObject().put("request_key", key)
                        .put("version_id", (receipts.size + 1).toString(16).padStart(32, '0'))
                        .put("route_id", body.optString("route_id", "c".repeat(32))).put("title", body.getString("title"))
                        .put("sha256", body.getString("expected_sha256")).put("policy", "gpx-whitelist-v2").put("state", "pending") }
                    if (failSubmit) throw IOException("lost response after server commit")
                    json(receipt, 201)
                }
                request.url.path.startsWith("/v1/publications/requests/") -> {
                    receipts[request.url.path.substringAfterLast('/')]?.let { json(it) }
                        ?: json(JSONObject().put("error", "not_found"), 404)
                }
                request.url.path.startsWith("/v1/publications/versions/") -> {
                    val versionId = request.url.path.removePrefix("/v1/publications/versions/").substringBefore('/')
                    val receipt = receipts.values.firstOrNull { it.getString("version_id") == versionId }
                    if (receipt == null) json(JSONObject().put("error", "not_found"), 404)
                    else if (request.method == "POST" && request.url.path.endsWith("/withdraw")) {
                        if (failWithdrawBeforeCommit) throw IOException("lost request before server commit")
                        receipt.put("state", "withdrawn")
                        if (failWithdrawAfterCommit) throw IOException("lost response after withdrawal")
                        json(receipt)
                    } else {
                        if (failVersionRead) throw IOException("cannot read actual version")
                        json(receipt)
                    }
                }
                else -> throw AssertionError(request.url.path)
            }
        })
        val controller = PublicationController(client, { listOfNotNull(row) }, { id -> row?.takeIf { it.id == id } },
            worker, { posted.execute(it) }, { state = it })
        init { client.login("member@example.test", "synthetic-password") }
        fun finish() { worker.drain(); posted.drain() }
        fun open() { controller.open(); finish() }
        fun local(title: String = "Public plan") {
            val value = checkNotNull(row)
            controller.prepareLocal(value.id, value.revision, title, 1, 1)
            finish()
        }
        fun ready() { open(); local(); controller.prepareServer(); finish() }
        fun submitted(): PublicationReceipt {
            ready(); controller.submit(); finish()
            return checkNotNull(state.receipt)
        }
    }

    @Test fun explicitLocalServerAndSubmitStagesUploadOnlyIndependentCleanCopy() {
        val h = Harness(); h.open()
        assertEquals(1, h.state.choices.size)
        h.local()
        assertEquals(4, h.state.localCopy?.pointCount)
        assertTrue(h.requests.none { it.method == "POST" && it.url.path.startsWith("/v1/publications") })
        val sourceBefore = checkNotNull(h.row).gpxBytes.copyOf()
        h.controller.prepareServer(); h.finish()
        assertNotNull(h.state.serverCopy)
        assertTrue(h.receipts.isEmpty())
        val sentPreview = JSONObject(String(h.requests.last().body!!, Charsets.UTF_8))
        val uploaded = Base64.getDecoder().decode(sentPreview.getString("gpx_base64"))
        assertFalse(String(uploaded, Charsets.UTF_8).contains("<time"))
        assertFalse(String(uploaded, Charsets.UTF_8).contains("private"))
        h.controller.submit(); h.finish()
        assertEquals("pending", h.state.receipt?.state)
        assertFalse(h.state.uncertain)
        assertEquals(1, h.receipts.size)
        assertArrayEquals(sourceBefore, checkNotNull(h.row).gpxBytes)
        assertTrue(h.state.message.orEmpty().contains("不代表"))
    }

    @Test fun fieldChangeClearsBothConfirmationsAndNextDraftUsesNewRequestKey() {
        val h = Harness(); h.ready()
        val oldKey = h.state.requestKey
        h.controller.invalidateDraft()
        assertNull(h.state.localCopy); assertNull(h.state.serverCopy); assertNull(h.state.requestKey)
        h.local("New title")
        assertNotEquals(oldKey, h.state.requestKey)
        h.controller.submit(); h.finish()
        assertTrue(h.receipts.isEmpty())
    }

    @Test fun changedSourceBeforeUploadRefusesStaleCopyAndDoesNotSendPost() {
        val h = Harness(); h.open(); h.local()
        h.row = checkNotNull(h.row).copy(revision = 2)
        h.controller.prepareServer(); h.finish()
        assertNull(h.state.serverCopy)
        assertNull(h.state.requestKey)
        assertNotNull(h.state.error)
        assertTrue(h.requests.none { it.url.path.endsWith("/preview") })
    }

    @Test fun lostSubmissionResponseRetainsExactKeyAndBytesForIdempotentRetryAndActualState() {
        val h = Harness(); h.ready()
        val key = h.state.requestKey
        val hash = h.state.serverCopy?.sha256
        h.failSubmit = true
        h.controller.submit(); h.finish()
        assertTrue(h.state.uncertain)
        assertEquals(key, h.state.requestKey)
        assertEquals(hash, h.state.serverCopy?.sha256)
        assertNull(h.state.receipt)
        h.receipts.getValue(checkNotNull(key)).put("state", "published")
        h.failSubmit = false
        h.controller.submit(); h.finish()
        assertEquals("published", h.state.receipt?.state)
        assertEquals(1, h.receipts.size)
        val submissions = h.requests.filter { it.url.path == "/v1/publications" && it.method == "POST" }
        assertEquals(2, submissions.size)
        assertArrayEquals(submissions[0].body, submissions[1].body)
    }

    @Test fun changedSourceAfterUnknownSubmissionRetainsRecoveryKeyAndCanQueryExistingReceipt() {
        val h = Harness(); h.ready()
        h.failSubmit = true
        h.controller.submit(); h.finish()
        val key = checkNotNull(h.state.requestKey)
        val hash = h.state.serverCopy?.sha256
        h.row = null
        h.controller.submit(); h.finish()
        assertTrue(h.state.uncertain)
        assertEquals(key, h.state.requestKey)
        assertEquals(hash, h.state.serverCopy?.sha256)
        h.controller.check(); h.finish()
        assertEquals(key, h.state.receipt?.requestKey)
        assertFalse(h.state.uncertain)
        assertEquals(1, h.receipts.size)
    }

    @Test fun leavingBeforeQueuedSubmitPreventsPostAndLatePreviewDoesNotRestoreDraft() {
        val h = Harness(); h.ready()
        h.controller.submit()
        h.controller.close()
        h.finish()
        assertFalse(h.state.active)
        assertTrue(h.receipts.isEmpty())
        h.open(); h.local()
        h.hook = { if (it.url.path.endsWith("/preview")) h.controller.close() }
        h.controller.prepareServer(); h.finish()
        assertFalse(h.state.active)
        assertNull(h.state.serverCopy)
    }

    @Test fun alreadySentPostMayCommitAfterCloseAndReopeningOnlyQueriesRecentReceipts() {
        val h = Harness(); h.ready()
        h.hook = { if (it.url.path == "/v1/publications" && it.method == "POST") h.controller.close() }
        h.controller.submit(); h.finish()
        assertFalse(h.state.active)
        assertEquals(1, h.receipts.size)
        val postCount = h.requests.count { it.url.path == "/v1/publications" && it.method == "POST" }
        h.hook = null
        h.open()
        assertEquals(1, h.state.receipts.size)
        assertNull(h.state.requestKey)
        assertEquals(postCount, h.requests.count { it.url.path == "/v1/publications" && it.method == "POST" })
    }

    @Test fun sessionChangeRejectsQueuedPublicationAndClearsOwnerDraft() {
        val h = Harness(); h.ready()
        h.controller.submit()
        h.client.logout()
        h.finish()
        assertNull(h.state.localCopy)
        assertNull(h.state.serverCopy)
        assertNull(h.state.requestKey)
        assertTrue(h.state.receipts.isEmpty())
        assertTrue(h.receipts.isEmpty())
    }

    @Test fun explicitUpdateCreatesNewDraftKeyAndBindsBothSubmissionAndRecoveryToTargetRoute() {
        val h = Harness(); val original = h.submitted()
        h.controller.startUpdate(original.versionId)
        assertEquals(original, h.state.updateTarget)
        assertNull(h.state.requestKey)
        h.local("Updated public plan")
        val key = checkNotNull(h.state.requestKey)
        assertNotEquals(original.requestKey, key)
        h.controller.prepareServer(); h.finish()
        h.failSubmit = true
        h.controller.submit(); h.finish()
        assertTrue(h.state.uncertain)
        val submitted = JSONObject(String(h.requests.last { it.url.path == "/v1/publications" && it.method == "POST" }.body!!,
            Charsets.UTF_8))
        assertEquals(original.routeId, submitted.getString("route_id"))
        val hash = h.state.serverCopy?.sha256
        h.controller.startNew()
        h.controller.startUpdate(original.versionId)
        h.controller.selectWithdrawal(original.versionId)
        assertEquals(key, h.state.requestKey)
        assertEquals(original.routeId, h.state.updateTarget?.routeId)
        assertEquals(hash, h.state.serverCopy?.sha256)
        assertNull(h.state.withdrawalTarget)
        h.controller.check(); h.finish()
        val updated = checkNotNull(h.state.receipt)
        assertEquals(original.routeId, updated.routeId)
        assertNotEquals(original.versionId, updated.versionId)
        assertEquals(2, h.receipts.size)
        assertEquals("pending", h.receipts.getValue(original.requestKey).getString("state"))
    }

    @Test fun selectingWithdrawalDoesNotPostUntilSecondExplicitConfirmation() {
        val h = Harness(); val receipt = h.submitted()
        val before = h.requests.size
        h.controller.selectWithdrawal(receipt.versionId)
        h.finish()
        assertEquals(before, h.requests.size)
        assertEquals(receipt, h.state.withdrawalTarget)
        h.controller.cancelWithdrawal()
        assertNull(h.state.withdrawalTarget)
        h.controller.selectWithdrawal(receipt.versionId)
        h.controller.confirmWithdrawal(); h.finish()
        assertEquals("withdrawn", h.state.receipts.single().state)
        assertNull(h.state.withdrawalTarget)
        assertFalse(h.state.withdrawalUncertain)
        assertEquals(1, h.requests.count { it.url.path.endsWith("/withdraw") })
        h.controller.selectWithdrawal(receipt.versionId)
        h.controller.confirmWithdrawal(); h.finish()
        assertEquals(1, h.requests.count { it.url.path.endsWith("/withdraw") })
    }

    @Test fun lostWithdrawalResponsePreservesTargetUntilExactVersionReadConfirmsWithdrawn() {
        val h = Harness(); val receipt = h.submitted()
        h.failWithdrawAfterCommit = true
        h.controller.selectWithdrawal(receipt.versionId)
        h.controller.confirmWithdrawal(); h.finish()
        assertTrue(h.state.withdrawalUncertain)
        assertEquals(receipt.versionId, h.state.withdrawalTarget?.versionId)
        assertEquals("pending", h.state.receipts.single().state)
        h.controller.refreshVersion(receipt.versionId); h.finish()
        assertEquals("withdrawn", h.state.receipts.single().state)
        assertNull(h.state.withdrawalTarget)
        assertFalse(h.state.withdrawalUncertain)
        assertTrue(h.requests.last().url.path.endsWith("/versions/${receipt.versionId}"))
    }

    @Test fun unknownWithdrawalStillPublishedCanBeReadAndExplicitlyRetriedWithoutChangingVersionOrReason() {
        val h = Harness(); val receipt = h.submitted()
        h.receipts.getValue(receipt.requestKey).put("state", "published")
        h.controller.refreshVersion(receipt.versionId); h.finish()
        h.failWithdrawBeforeCommit = true
        h.controller.selectWithdrawal(receipt.versionId)
        h.controller.confirmWithdrawal("Original withdrawal reason"); h.finish()
        assertTrue(h.state.withdrawalUncertain)
        h.controller.refreshVersion(receipt.versionId); h.finish()
        assertEquals("published", h.state.withdrawalTarget?.state)
        assertTrue(h.state.withdrawalUncertain)
        h.failWithdrawBeforeCommit = false
        h.controller.confirmWithdrawal("Changed reason must not replace uncertain operation"); h.finish()
        val posts = h.requests.filter { it.url.path.endsWith("/withdraw") }
        assertEquals(2, posts.size)
        assertEquals(posts[0].url, posts[1].url)
        assertArrayEquals(posts[0].body, posts[1].body)
        assertFalse(h.state.withdrawalUncertain)
        assertEquals("withdrawn", h.state.receipts.single().state)
    }

    @Test fun knownRemovedOrRejectedTerminalStateClearsUnknownWithdrawalWithoutClaimingWithdrawalSucceeded() {
        for (terminal in listOf("removed", "rejected")) {
            val h = Harness(); val receipt = h.submitted()
            h.failWithdrawBeforeCommit = true
            h.controller.selectWithdrawal(receipt.versionId)
            h.controller.confirmWithdrawal(); h.finish()
            assertTrue(h.state.withdrawalUncertain)
            h.receipts.getValue(receipt.requestKey).put("state", terminal)
            h.controller.refreshVersion(receipt.versionId); h.finish()
            assertEquals(terminal, h.state.receipts.single().state)
            assertNull(h.state.withdrawalTarget)
            assertFalse(h.state.withdrawalUncertain)
            assertNull(h.state.error)
            assertFalse(h.state.message.orEmpty().contains("已撤回"))
            assertTrue(h.state.message.orEmpty().contains("实际状态"))
        }
    }

    @Test fun versionReadFailurePreservesOldReceiptAndDoesNotCallItLatest() {
        val h = Harness(); val receipt = h.submitted()
        h.failVersionRead = true
        h.controller.refreshVersion(receipt.versionId); h.finish()
        assertEquals(receipt, h.state.receipts.single())
        assertNull(h.state.message)
        assertTrue(h.state.error.orEmpty().contains("此前回执"))
        assertTrue(h.state.error.orEmpty().contains("不能当作最新"))
    }

    @Test fun leavingBeforeQueuedWithdrawalPreventsPostAndAlreadySentLateReplyCannotReopenPage() {
        val h = Harness(); val receipt = h.submitted()
        h.controller.selectWithdrawal(receipt.versionId)
        h.controller.confirmWithdrawal()
        h.controller.close(); h.finish()
        assertTrue(h.requests.none { it.url.path.endsWith("/withdraw") })
        h.open()
        h.hook = { if (it.url.path.endsWith("/withdraw")) h.controller.close() }
        h.controller.selectWithdrawal(receipt.versionId)
        h.controller.confirmWithdrawal(); h.finish()
        assertFalse(h.state.active)
        assertTrue(h.state.receipts.isEmpty())
        assertEquals("withdrawn", h.receipts.getValue(receipt.requestKey).getString("state"))
        h.hook = null
        h.open()
        assertEquals("withdrawn", h.state.receipts.single().state)
    }

    @Test fun lateVersionStateReadFromOldAccountCannotPopulateNewAccountPage() {
        val h = Harness(); val receipt = h.submitted()
        h.hook = { request ->
            if (request.url.path == "/v1/publications/versions/${receipt.versionId}") {
                h.hook = null
                h.loginUserId = "d".repeat(32)
                h.client.login("another@example.test", "synthetic-password")
            }
        }
        h.controller.refreshVersion(receipt.versionId); h.finish()
        assertTrue(h.state.receipts.isEmpty())
        assertNull(h.state.receipt)
        assertNull(h.state.withdrawalTarget)
        assertNotNull(h.state.error)
    }
    @Test fun historyReadsPastTwentyAndFailedPageKeepsOffsetAndRefreshResets() {
        val h = Harness()
        repeat(23) { i ->
            val key = (i + 1).toString(16).padStart(32, '0')
            h.receipts[key] = JSONObject().put("request_key", key).put("version_id", key)
                .put("route_id", "c".repeat(32)).put("title", "Public $i")
                .put("sha256", "a".repeat(64)).put("policy", "gpx-whitelist-v2").put("state", "pending")
        }
        h.open()
        assertEquals(20, h.state.receipts.size); assertTrue(h.state.receiptsHasMore)
        h.failList = true; h.controller.loadMoreReceipts(); h.finish()
        assertEquals(20, h.state.receipts.size); assertTrue(h.state.receiptsHasMore)
        h.failList = false; h.controller.loadMoreReceipts(); h.finish()
        assertEquals(23, h.state.receipts.size); assertFalse(h.state.receiptsHasMore)
        assertTrue(h.requests.last().url.query.contains("offset=20"))
        h.controller.refreshReceipts(); h.finish()
        assertEquals(20, h.state.receipts.size)
        assertTrue(h.requests.last().url.query.contains("offset=0"))
    }

    @Test fun unknownWithdrawalBlocksHistoryWithoutLosingBoundTarget() {
        val h = Harness(); val receipt = h.submitted()
        h.failWithdrawBeforeCommit = true
        h.controller.selectWithdrawal(receipt.versionId); h.controller.confirmWithdrawal(); h.finish()
        val count = h.requests.size
        h.controller.refreshReceipts(); h.controller.loadMoreReceipts(); h.finish()
        assertEquals(count, h.requests.size)
        assertEquals(receipt.versionId, h.state.withdrawalTarget?.versionId)
        assertTrue(h.state.withdrawalUncertain)
    }

}
