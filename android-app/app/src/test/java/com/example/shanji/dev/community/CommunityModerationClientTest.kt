package com.example.shanji.dev.community

import java.io.IOException
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CommunityModerationClientTest {
    private val user = "a".repeat(32)
    private val version = "b".repeat(32)
    private val route = "c".repeat(32)
    private val report = "d".repeat(32)
    private val privateDetail = "Private risk details"
    private fun copy() = PublicationCopies.clean("""<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1"><trk><trkseg><trkpt lat="30" lon="118"/><trkpt lat="31" lon="119"><ele>200</ele></trkpt></trkseg></trk></gpx>""".toByteArray(), 0, 0)
    private fun json(value: JSONObject, status: Int = 200) = CommunityResponse(status,
        mapOf("Content-Type" to "application/json"), value.toString().toByteArray())
    private fun login() = json(JSONObject().put("access_token", "synthetic_" + "x".repeat(32))
        .put("token_type", "Bearer").put("expires_in", 3600).put("user_id", user))
    private fun item(state: String = "pending"): JSONObject = JSONObject().put("version_id", version).put("route_id", route)
        .put("title", "Public plan").put("sha256", copy().sha256).put("policy", "gpx-whitelist-v2").put("state", state)
        .put("point_count", 2).put("segment_count", 1).put("bounds", JSONArray("[30,118,31,119]"))
        .put("profile", JSONArray("[[[30,118,null],[31,119,200]]]"))
    private fun canonical(): JSONObject = JSONObject().put("gpx_base64", Base64.getEncoder().encodeToString(copy().content))
        .put("sha256", copy().sha256).put("policy", "gpx-whitelist-v2").put("point_count", 2).put("segment_count", 1)
        .put("version_id", version).put("route_id", route).put("title", "Public plan").put("state", "pending")
    private fun risk(state: String = "open", detailed: Boolean = true, remove: Boolean? = null): JSONObject = JSONObject()
        .put("id", report).put("reporter", user).put("version_id", version).put("category", "danger").put("detail", privateDetail)
        .put("state", state).put("reason", if (state == "open") JSONObject.NULL else "Controlled decision")
        .also { if (detailed) it.put("remove", remove ?: JSONObject.NULL) }
    private fun member(state: String = "open") = JSONObject().put("id", report).put("version_id", version)
        .put("category", "danger").put("detail", privateDetail).put("state", state)
    private fun authenticated(transport: (CommunityRequest) -> CommunityResponse): CommunityClient =
        CommunityClient("https://community.example.test", CommunityTransport { request ->
            if (request.url.path.endsWith("/login")) login() else transport(request)
        }).also { it.login("member@example.test", "synthetic-password") }

    @Test fun administratorCanReadCanonicalPendingCopyThenReviewAndResolveWithActualReadbacks() {
        var reviewed = false
        var resolved = false
        val requests = mutableListOf<CommunityRequest>()
        val client = authenticated { request ->
            requests += request
            when {
                request.url.path.endsWith("/capabilities") -> json(JSONObject().put("can_moderate", true))
                request.url.path.endsWith("/moderation") -> json(JSONObject().put("items", JSONArray().put(item())))
                request.url.path.endsWith("/copy") -> json(canonical())
                request.url.path.endsWith("/review") -> { reviewed = true; CommunityResponse(204) }
                request.url.path == "/v1/admin/versions/$version" -> json(item(if (reviewed) "published" else "pending"))
                request.url.path == "/v1/admin/reports" -> json(JSONObject().put("items", JSONArray().put(risk(detailed = false))))
                request.url.path.endsWith("/resolve") -> { resolved = true; CommunityResponse(204) }
                else -> json(risk(if (resolved) "resolved" else "open", remove = if (resolved) false else null))
            }
        }
        client.adminCheck()
        val pending = client.moderationQueue().single()
        assertArrayEquals(copy().content, client.moderationCopy(pending).content)
        assertEquals("published", client.reviewVersion(pending, true, "Approved canonical copy").state)
        val open = client.riskQueue().single()
        assertEquals(open, client.riskDetail(open))
        val result = client.resolveRisk(open, false, "Controlled decision")
        assertEquals("resolved", result.state)
        assertEquals("dismiss", result.resolution)
        assertTrue(requests.none { it.url.path.startsWith("/v1/versions/") })
        assertTrue(requests.filter { it.method == "POST" }.all { it.maxRequestBytes == 16 * 1024 })
    }

    @Test fun pendingRemainsUnavailableThroughPublicPreviewDecoder() {
        val client = authenticated { request ->
            if (request.url.path.endsWith("/moderation")) json(JSONObject().put("items", JSONArray().put(item())))
            else json(item())
        }
        assertEquals("pending", client.moderationQueue().single().state)
        assertEquals("invalid_preview", assertThrows(CommunityException::class.java) { client.preview(version) }.code)
    }

    @Test fun administratorCopyRejectsMismatchedVersionHashPolicyCountsOrState() {
        var value = canonical()
        val client = authenticated { request -> if (request.url.path.endsWith("/moderation"))
            json(JSONObject().put("items", JSONArray().put(item()))) else json(value) }
        val expected = client.moderationQueue().single()
        for (invalid in listOf(canonical().put("version_id", user), canonical().put("route_id", user),
            canonical().put("sha256", "0".repeat(64)), canonical().put("policy", "other"),
            canonical().put("point_count", 999), canonical().put("state", "published"))) {
            value = invalid
            assertThrows(CommunityException::class.java) { client.moderationCopy(expected) }
        }
    }

    @Test fun riskReadbackBindsPrivateIdentityAndDecisionWithoutLeakingItInToString() {
        var response = risk("resolved", remove = true)
        val expected = ModerationWire.adminRisk(risk(), true)
        val client = authenticated { json(response) }
        val actual = client.riskDetail(expected)
        assertEquals("remove", actual.resolution)
        assertFalse(actual.toString().contains(privateDetail))
        assertFalse(actual.toString().contains("Controlled decision"))
        for (invalid in listOf(risk().put("id", user), risk().put("reporter", report), risk().put("version_id", report),
            risk().put("detail", "Altered"), risk().put("category", "privacy"), risk("resolved").put("remove", "true"))) {
            response = invalid
            assertThrows(CommunityException::class.java) { client.riskDetail(expected) }
        }
    }

    @Test fun memberReportUsesClientIdThenExactOwnerOnlyReadbackAndNeverIncludesAdminFields() {
        val requests = mutableListOf<CommunityRequest>()
        val client = authenticated { request ->
            requests += request
            if (request.method == "POST") json(JSONObject().put("report_id", report), 201)
            else if (request.url.path.startsWith("/v1/reports/")) json(member())
            else json(item("published"))
        }
        val preview = client.preview(version)
        val result = client.reportVersion(preview, "danger", "  $privateDetail  ", report)
        assertEquals(privateDetail, result.detail)
        assertFalse(result.toString().contains(privateDetail))
        val body = JSONObject(String(requests.single { it.method == "POST" }.body!!, Charsets.UTF_8))
        assertEquals(report, body.getString("report_id"))
        assertEquals(privateDetail, body.getString("detail"))
        assertEquals(setOf("report_id", "category", "detail"), body.keys().asSequence().toSet())
        assertEquals(result, client.memberReport(report, version, "danger", privateDetail))
    }

    @Test fun lostMemberReportPostCanBeRecoveredByOriginalClientIdWithoutReposting() {
        var reportCreated = false
        var posts = 0
        val client = authenticated { request ->
            when {
                request.method == "POST" -> { reportCreated = true; posts++; throw IOException("lost response") }
                request.url.path.startsWith("/v1/reports/") && reportCreated -> json(member())
                else -> json(item("published"))
            }
        }
        val preview = client.preview(version)
        assertEquals("network_unavailable", assertThrows(CommunityException::class.java) {
            client.reportVersion(preview, "danger", privateDetail, report)
        }.code)
        assertEquals("open", client.memberReport(report, version, "danger", privateDetail).state)
        assertEquals(1, posts)
    }

    @Test fun originalMutationTicketCannotReadPrivateResultAsReplacementAccount() {
        lateinit var client: CommunityClient
        var adminReads = 0
        client = authenticated { request ->
            when {
                request.url.path.endsWith("/moderation") -> json(JSONObject().put("items", JSONArray().put(item())))
                request.url.path.endsWith("/review") -> {
                    client.login("other@example.test", "synthetic-password")
                    CommunityResponse(204)
                }
                else -> { adminReads++; json(item("published")) }
            }
        }
        val expected = client.moderationQueue().single()
        assertEquals("stale_request", assertThrows(CommunityException::class.java) {
            client.reviewVersion(expected, true, "Reviewed")
        }.code)
        assertEquals(0, adminReads)
        assertNotNull(client.account())
    }

    @Test fun capabilityAndReportPermissionsKeep403ButInvalidate401AndRejectPrivateFieldInjection() {
        var status = 403
        var memberFields = false
        val client = authenticated {
            if (memberFields) json(member().put("reason", "administrator private reason"))
            else CommunityResponse(status)
        }
        assertEquals("forbidden", assertThrows(CommunityException::class.java) { client.adminCheck() }.code)
        assertNotNull(client.account())
        memberFields = true
        assertThrows(CommunityException::class.java) { client.memberReport(report) }
        memberFields = false
        status = 401
        assertEquals("unauthorized", assertThrows(CommunityException::class.java) { client.riskQueue() }.code)
        assertNull(client.account())
    }

    @Test fun actualHttpModerationAndPrivateRiskReceiptsReplayWithoutPublicPendingAccess() {
        val loader = checkNotNull(javaClass.classLoader)
        fun fixture(name: String): ByteArray = checkNotNull(loader.getResourceAsStream("community/moderation/$name.json")).use { it.readBytes() }
        val pendingBytes = fixture("pending")
        val copyBytes = fixture("copy")
        val reviewedBytes = fixture("reviewed")
        val reportBytes = fixture("report")
        val resolvedBytes = fixture("resolved")
        val memberBytes = fixture("member")
        var reviewed = false
        var resolved = false
        val client = authenticated { request ->
            if (request.url.path.endsWith("/review")) { reviewed = true; CommunityResponse(204) }
            else if (request.url.path.endsWith("/resolve")) { resolved = true; CommunityResponse(204) }
            else {
                val body = when {
                    request.url.path.endsWith("/moderation") -> JSONObject().put("items", JSONArray().put(JSONObject(String(pendingBytes, Charsets.UTF_8))))
                        .toString().toByteArray()
                    request.url.path.endsWith("/copy") -> copyBytes
                    request.url.path.startsWith("/v1/admin/versions/") -> if (reviewed) reviewedBytes else pendingBytes
                    request.url.path.startsWith("/v1/admin/reports/") -> if (resolved) resolvedBytes else reportBytes
                    else -> memberBytes
                }
                CommunityResponse(200, mapOf("Content-Type" to "application/json"), body)
            }
        }
        val pending = client.moderationQueue().single()
        assertEquals(pending.sha256, client.moderationCopy(pending).sha256)
        assertEquals("published", client.reviewVersion(pending, true, "Fixture review").state)
        val report = ModerationWire.adminRisk(JSONObject(String(reportBytes, Charsets.UTF_8)), true)
        assertEquals("resolved", client.resolveRisk(report, true, "Fixture decision").state)
        val member = client.memberReport(report.id, report.versionId, report.category, report.detail)
        assertEquals("resolved", member.state)
    }
}
