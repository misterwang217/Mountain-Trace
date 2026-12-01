package com.example.shanji.dev.ui

import com.example.shanji.dev.community.*
import java.io.IOException
import java.util.ArrayDeque
import java.util.Base64
import java.util.concurrent.Executor
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal class ModerationTestQueue : Executor {
    private val tasks = ArrayDeque<Runnable>()
    override fun execute(command: Runnable) { tasks.add(command) }
    fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
}
internal class ModerationHarness {
    val worker = ModerationTestQueue()
    val main = ModerationTestQueue()
    val requests = mutableListOf<CommunityRequest>()
    var reportCount = 1
    var failQueue = false
    var permitted = true
    var failMutation = false
    var versionState = "pending"
    var reportState = "open"
    var member: JSONObject? = null
    val id = "b".repeat(32)
    val reportId = "d".repeat(32)
    val copy = PublicationCopies.clean("<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"1.1\"><trk><trkseg><trkpt lat=\"30\" lon=\"118\"/><trkpt lat=\"30.1\" lon=\"118.1\"/></trkseg></trk></gpx>".toByteArray(), 0, 0)
    fun previewJson() = JSONObject().put("version_id", id).put("route_id", "c".repeat(32)).put("title", "Synthetic")
        .put("sha256", copy.sha256).put("policy", "gpx-whitelist-v2").put("state", versionState)
        .put("point_count", 2).put("segment_count", 1).put("bounds", JSONArray(listOf(30.0,118.0,30.1,118.1)))
        .put("profile", JSONArray().put(JSONArray().put(JSONArray(listOf(30.0,118.0,JSONObject.NULL))).put(JSONArray(listOf(30.1,118.1,JSONObject.NULL)))))
    fun preview() = CommunityPreview(id, "c".repeat(32), "Synthetic", copy.sha256, "gpx-whitelist-v2", "published", 2,1,
        listOf(30.0,118.0,30.1,118.1),listOf(listOf(CommunityPoint(30.0,118.0,null),CommunityPoint(30.1,118.1,null))))
    fun risk(detail: Boolean) = JSONObject().put("id",reportId).put("reporter","a".repeat(32)).put("version_id",id)
        .put("category","privacy").put("detail","private synthetic").put("state",reportState)
        .put("reason",if(reportState=="open") JSONObject.NULL else "reviewed").also { if(detail) it.put("remove",if(reportState=="open") JSONObject.NULL else false) }
    private fun json(value: JSONObject, code:Int=200) = CommunityResponse(code,mapOf("Content-Type" to "application/json"),value.toString().toByteArray())
    val client = CommunityClient("https://community.example.test", CommunityTransport { request ->
        requests += request
        val path=request.url.path
        when {
            path.endsWith("/login") -> json(JSONObject().put("access_token","synthetic_"+"x".repeat(32)).put("token_type","Bearer").put("expires_in",3600).put("user_id","a".repeat(32)))
            path.endsWith("/capabilities") -> if(permitted) json(JSONObject().put("can_moderate",true)) else json(JSONObject().put("error","forbidden"),403)
            path=="/v1/admin/moderation" -> json(JSONObject().put("items",JSONArray().put(previewJson())))
            path=="/v1/admin/reports" -> {
                if (failQueue) throw IOException("queue lost")
                val offset = request.url.query.substringAfter("offset=").substringBefore("&").toInt()
                val rows = JSONArray()
                for (n in offset until minOf(offset + 20, reportCount)) rows.put(risk(false).put("id", if (reportCount == 1) reportId else n.toString(16).padStart(32, '0')))
                json(JSONObject().put("items", rows))
            }
            path.endsWith("/copy") -> json(JSONObject().put("gpx_base64",Base64.getEncoder().encodeToString(copy.content)).put("sha256",copy.sha256)
                .put("policy","gpx-whitelist-v2").put("point_count",2).put("segment_count",1).put("version_id",id).put("route_id","c".repeat(32)).put("title","Synthetic").put("state",versionState))
            path.endsWith("/review") -> { versionState="rejected"; if(failMutation) throw IOException("lost"); CommunityResponse(204) }
            path.startsWith("/v1/admin/versions/") -> json(previewJson())
            path.endsWith("/resolve") -> { reportState="resolved"; if(failMutation) throw IOException("lost"); CommunityResponse(204) }
            path.startsWith("/v1/admin/reports/") -> json(risk(true).put("id",path.substringAfterLast("/")))
            request.method=="POST" && path.endsWith("/reports") -> {
                val body=JSONObject(String(request.body!!,Charsets.UTF_8))
                member=JSONObject().put("id",body.getString("report_id")).put("version_id",id).put("category",body.getString("category")).put("detail",body.getString("detail")).put("state","open")
                if(failMutation) throw IOException("lost")
                json(JSONObject().put("report_id",body.getString("report_id")),201)
            }
            path=="/v1/reports" -> {
                if (failQueue) throw IOException("lost")
                val offset = request.url.query.substringAfter("offset=").toInt()
                val rows = JSONArray()
                for (n in offset until minOf(offset + 20, reportCount)) rows.put(JSONObject().put("id", n.toString(16).padStart(32,'0')).put("version_id",id).put("category","privacy").put("detail","private synthetic").put("state","open"))
                json(JSONObject().put("items",rows))
            }
            path.startsWith("/v1/reports/") -> member?.let { json(it) } ?: json(JSONObject().put("error","forbidden"),403)
            else -> error("Unexpected $path")
        }
    }).also { it.login("synthetic@example.test","synthetic-password") }
    fun drain() { worker.drain(); main.drain() }
    fun mutations() = requests.filter { it.method=="POST" && !it.url.path.endsWith("/login") }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],manifest=Config.NONE)
class GovernanceControllerTest {
    private fun controller(h:ModerationHarness)=GovernanceController(h.client,h.worker,{h.main.execute(Runnable(it))},{})
    @Test fun reportPagesKeepContentOnFailureAndStopAtEmptyThenRefresh() {
        val h=ModerationHarness();h.reportCount=40;val c=controller(h);c.open();h.drain()
        assertEquals(20,c.state.reports.size);assertTrue(c.state.canLoadNextReports)
        h.failQueue=true;c.nextReports();h.drain();assertEquals(20,c.state.reports.size)
        h.failQueue=false;c.nextReports();h.drain();assertEquals(40,c.state.reports.size)
        c.nextReports();h.drain();assertFalse(c.state.canLoadNextReports);assertEquals(40,c.state.reports.size)
        c.refresh();h.drain();assertEquals(20,c.state.reports.size)
    }
    @Test fun unknownActionBlocksRefreshAndPagingAndCloseInvalidatesRead() {
        val h=ModerationHarness();h.reportCount=40;val c=controller(h);c.open();h.drain()
        c.openReport(c.state.reports.first().id);h.drain();c.selectResolution(false,"reason")
        h.failMutation=true;c.confirmAction();h.drain();val action=c.state.action;assertNotNull(action);assertTrue(c.state.uncertain);val count=h.requests.size
        c.refresh();c.nextReports();h.drain();assertEquals(count,h.requests.size);assertEquals(action,c.state.action)
        c.close();c.open();h.drain();c.nextReports();h.worker.drain();c.close();h.main.drain();assertFalse(c.state.active);assertTrue(c.state.reports.isEmpty())
    }
    @Test fun roleDeniedDoesNotReadQueueOrClearMemberSession() {
        val h=ModerationHarness(); h.permitted=false; val c=controller(h); c.open(); h.drain()
        assertFalse(c.state.authorized); assertNotNull(h.client.account()); assertTrue(c.state.versions.isEmpty())
        assertFalse(h.requests.any { it.url.path=="/v1/admin/moderation" })
    }
    @Test fun reviewNeedsCanonicalCopyAndExplicitSecondConfirmation() {
        val h=ModerationHarness(); val c=controller(h); c.open();h.drain();c.selectReview(false,"reason");assertNull(c.state.action)
        c.openVersion(h.id);h.drain();assertNotNull(c.state.canonicalCopy);c.selectReview(false,"reason");assertTrue(h.mutations().isEmpty())
        c.confirmAction();h.drain();assertEquals("rejected",c.state.version?.state);assertNull(c.state.action);assertEquals(1,h.mutations().size)
    }
    @Test fun unknownReviewKeepsTargetAndReadbackSettlesActualOtherDecision() {
        val h=ModerationHarness();val c=controller(h);c.open();h.drain();c.openVersion(h.id);h.drain();c.selectReview(true,"reason")
        h.failMutation=true;c.confirmAction();h.drain();assertTrue(c.state.uncertain);assertNotNull(c.state.action)
        c.queryAction();h.drain();assertFalse(c.state.uncertain);assertEquals("rejected",c.state.version?.state);assertTrue(c.state.message!!.contains("不归因"))
    }
    @Test fun riskNeedsDetailThenConfirmationAndReadsDismissal() {
        val h=ModerationHarness();val c=controller(h);c.open();h.drain();c.selectResolution(false,"reason");assertNull(c.state.action)
        c.openReport(h.reportId);h.drain();c.selectResolution(false,"reason");assertTrue(h.mutations().isEmpty());c.confirmAction();h.drain()
        assertEquals("dismiss",c.state.report?.resolution);assertNull(c.state.action)
    }
    @Test fun closingQueuedReadClearsPrivateDataAndPreventsRequest() {
        val h=ModerationHarness();val c=controller(h);c.open();c.close();h.drain();assertFalse(c.state.active);assertTrue(h.requests.none { it.url.path.contains("/admin/") })
    }
    @Test fun closingQueuedMutationNeverSendsAndClearsExactCopy() {
        val h=ModerationHarness();val c=controller(h);c.open();h.drain();c.openVersion(h.id);h.drain();c.selectReview(true,"private reason");c.confirmAction();c.close();h.drain()
        assertTrue(h.mutations().isEmpty());assertNull(c.state.canonicalCopy);assertNull(c.state.action)
    }
}
