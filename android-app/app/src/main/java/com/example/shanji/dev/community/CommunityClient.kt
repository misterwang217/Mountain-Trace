package com.example.shanji.dev.community

import com.example.shanji.dev.domain.track.sha256
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Collections
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

data class CommunityAccount(val userId: String)
data class CommunityPoint(val latitude: Double, val longitude: Double, val elevationM: Double?)
data class CommunityPreview(val versionId: String, val routeId: String, val title: String, val sha256: String,
    val policy: String, val state: String, val pointCount: Int, val segmentCount: Int,
    val bounds: List<Double>, val profile: List<List<CommunityPoint>>)

/** Only a client's successful download can supply its private owner identity. Bytes are defensive copies. */
class VerifiedCommunityDownload internal constructor(private val owner: Any, internal val generation: Long,
    val userId: String, val routeId: String, val versionId: String, val title: String, val sha256: String,
    bytes: ByteArray) {
    private val content = bytes.copyOf()
    val gpxBytes: ByteArray get() = content.copyOf()
    internal fun belongsTo(value: Any): Boolean = owner === value
    override fun toString(): String = "VerifiedCommunityDownload(versionId=$versionId, bytes=${content.size})"
}

/** Synchronous API: use a worker thread. Sessions are process memory only; personal data is never cleared. */
class CommunityClient(baseUrl: String, private val transport: CommunityTransport = HttpsCommunityTransport(),
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private class Session(val token: String, val userId: String, val expiresAt: Long) {
        override fun toString(): String = "CommunitySession(redacted)"
    }
    private class Ticket(val generation: Long, val session: Session)
    private val origin = baseOrigin(baseUrl)
    private val lock = Any()
    private val owner = Any()
    private var generation = 0L
    private var session: Session? = null

    fun account(): CommunityAccount? = synchronized(lock) {
        expire()
        session?.let { CommunityAccount(it.userId) }
    }

    fun register(email: String, password: String, invite: String): EnrollmentResult {
        val address = EnrollmentWire.credentials(email, password)
        val code = EnrollmentWire.token(invite)
        return enrollment(EnrollmentAction.REGISTER, "/v1/auth/register", JSONObject()
            .put("email", address).put("password", password).put("invite", code))
    }

    fun verifyEmail(verificationToken: String): EnrollmentResult = enrollment(EnrollmentAction.VERIFY,
        "/v1/auth/verify", JSONObject().put("verification_token", EnrollmentWire.token(verificationToken)))

    fun resendVerification(email: String, password: String): EnrollmentResult {
        val address = EnrollmentWire.credentials(email, password)
        return enrollment(EnrollmentAction.RESEND, "/v1/auth/resend-verification", JSONObject()
            .put("email", address).put("password", password))
    }

    /** Public identity actions never adopt or invalidate an authenticated session, including HTTP 401. */
    private fun enrollment(action: EnrollmentAction, path: String, body: JSONObject): EnrollmentResult {
        val operation = synchronized(lock) {
            expire()
            if (session != null) fail("enrollment_requires_signed_out")
            generation
        }
        fun stillCurrent() = synchronized(lock) {
            if (generation != operation || session != null) fail("stale_request")
        }
        val response = try {
            request("POST", path, null, body.toString().toByteArray(Charsets.UTF_8), 16 * 1024, readUnauthorizedBody = true)
        } catch (_: Exception) {
            stillCurrent()
            return EnrollmentResult(EnrollmentOutcome.UNKNOWN, errorCode = "enrollment_result_unknown")
        }
        stillCurrent()
        val result = try { EnrollmentWire.parse(action, response.status, json(response)) }
            catch (_: Exception) { EnrollmentResult(EnrollmentOutcome.UNKNOWN, errorCode = "enrollment_result_unknown") }
        stillCurrent()
        return result
    }

    fun login(email: String, password: String): CommunityAccount {
        return beginLogin(email, password).invoke()
    }

    /** Reserve the attempt before queueing work, so leaving the page can invalidate even a queued login. */
    fun beginLogin(email: String, password: String): () -> CommunityAccount {
        if (email.length !in 3..254 || password.length !in 12..128) fail("invalid_credentials")
        val operation = synchronized(lock) { clear(); generation }
        val started = nowMillis()
        return {
            synchronized(lock) { if (generation != operation) fail("stale_request") }
            val body = JSONObject().put("email", email).put("password", password).toString().toByteArray(Charsets.UTF_8)
            val response = request("POST", "/v1/auth/login", null, body, JSON_MAX_BYTES)
            synchronized(lock) { if (generation != operation) fail("stale_request") }
            if (response.status != 200) statusFailure(response)
            val json = json(response)
            keys(json, setOf("access_token", "token_type", "expires_in", "user_id"))
            val token = string(json, "access_token")
            if (!token.matches(Regex("[A-Za-z0-9_-]{20,512}")) || string(json, "token_type") != "Bearer" ||
                integer(json, "expires_in") != 3600L) fail("invalid_response")
            val userId = string(json, "user_id").also { id(it) }
            val expiresAt = started + 3_600_000L
            synchronized(lock) {
                if (generation != operation) fail("stale_request")
                if (nowMillis() >= expiresAt) fail("unauthorized")
                session = Session(token, userId, expiresAt)
                CommunityAccount(userId)
            }
        }
    }

    /** Local logout is immediate even offline. No late remote response can restore or clear a newer login. */
    fun logout() {
        beginLogout().invoke()
    }

    /** Clear synchronously; the returned worker-only action revokes only the captured old session. */
    fun beginLogout(): () -> Unit {
        val old = synchronized(lock) { val previous = session; clear(); previous }
        return {
            if (old != null) {
                val response = request("POST", "/v1/auth/logout", old.token, null, JSON_MAX_BYTES)
                if (response.status != 204 && response.status != 401) statusFailure(response)
            }
        }
    }

    fun me(): CommunityAccount {
        val (ticket, response) = authorized("/v1/auth/me")
        val json = json(response)
        keys(json, setOf("user_id"))
        val user = string(json, "user_id")
        if (user != ticket.session.userId) fail("identity_mismatch")
        return synchronized(lock) { current(ticket); CommunityAccount(user) }
    }

    fun discover(limit: Int = 20, offset: Int = 0): List<CommunityPreview> {
        if (limit !in 1..100 || offset < 0) fail("invalid_page")
        val (ticket, response) = authorized("/v1/routes?limit=$limit&offset=$offset")
        val json = json(response)
        keys(json, setOf("items"))
        val array = json.opt("items") as? JSONArray ?: fail("invalid_response")
        if (array.length() > limit) fail("invalid_response")
        val result = (0 until array.length()).map { previewObject(array.opt(it) as? JSONObject ?: fail("invalid_response")) }
        return synchronized(lock) { current(ticket); Collections.unmodifiableList(result) }
    }

    /** Exact downloaded provenance only; no GPX bytes are transmitted. */
    fun distributionStatus(routeId: String, versionId: String, expectedSha256: String): String {
        id(routeId); id(versionId)
        if (!expectedSha256.matches(Regex("[0-9a-f]{64}"))) fail("invalid_hash")
        val (ticket, response) = authorized("/v1/versions/$versionId/distribution-status", 4096)
        val value = json(response)
        keys(value, setOf("route_id", "version_id", "sha256", "state"))
        if (string(value, "route_id") != routeId || string(value, "version_id") != versionId ||
            string(value, "sha256") != expectedSha256) fail("identity_mismatch")
        val state = string(value, "state")
        if (state !in setOf("published", "withdrawn", "removed")) fail("invalid_response")
        return synchronized(lock) { current(ticket); state }
    }

    fun preview(versionId: String): CommunityPreview {
        id(versionId)
        val (ticket, response) = authorized("/v1/versions/$versionId/preview")
        val result = previewObject(json(response))
        if (result.versionId != versionId) fail("identity_mismatch")
        return synchronized(lock) { current(ticket); result }
    }

    fun download(preview: CommunityPreview): VerifiedCommunityDownload {
        id(preview.routeId); id(preview.versionId)
        if (preview.state != "published" || !hash(preview.sha256) || preview.title.isBlank() || preview.title.length > 120) {
            fail("invalid_preview")
        }
        val (ticket, response) = authorized("/v1/versions/${preview.versionId}/gpx", GPX_MAX_BYTES)
        if (mediaType(response) != "application/gpx+xml") fail("invalid_content_type")
        if (response.header("X-Content-SHA256") != preview.sha256 || response.header("X-Route-Id") != preview.routeId ||
            response.header("X-Version-Id") != preview.versionId) fail("identity_mismatch")
        if (response.body.isEmpty() || response.body.size > GPX_MAX_BYTES || sha256(response.body) != preview.sha256) {
            fail("download_hash_mismatch")
        }
        return synchronized(lock) {
            current(ticket)
            VerifiedCommunityDownload(owner, ticket.generation, ticket.session.userId, preview.routeId,
                preview.versionId, preview.title, preview.sha256, response.body)
        }
    }

    fun preparePublication(copy: PublicationCopy): PublicationCopy {
        val body = JSONObject().put("gpx_base64", Base64.getEncoder().encodeToString(copy.content)).toString().toByteArray(Charsets.UTF_8)
        val (ticket, response) = authorized("/v1/publications/preview", method = "POST", body = body,
            maxRequestBytes = PublicationWire.MAX_REQUEST_BYTES)
        val result = PublicationWire.copy(json(response))
        return synchronized(lock) { current(ticket); result }
    }

    fun submitPublication(requestKey: String, title: String, copy: PublicationCopy, routeId: String? = null): PublicationReceipt {
        if (!PublicationWire.validId(requestKey) || title.isBlank() || title != title.trim() || title.length > 120 ||
            routeId != null && !PublicationWire.validId(routeId)) fail("invalid_publication")
        val value = JSONObject().put("request_key", requestKey).put("title", title)
            .put("gpx_base64", Base64.getEncoder().encodeToString(copy.content)).put("expected_sha256", copy.sha256)
            .put("expected_policy", PublicationWire.POLICY)
        if (routeId != null) value.put("route_id", routeId)
        val body = value.toString().toByteArray(Charsets.UTF_8)
        val (ticket, response) = authorized("/v1/publications", method = "POST", body = body,
            maxRequestBytes = PublicationWire.MAX_REQUEST_BYTES, expectedStatus = 201)
        val receipt = PublicationWire.receipt(json(response), requestKey, title, copy.sha256, routeId = routeId)
        return synchronized(lock) { current(ticket); receipt }
    }

    fun publicationReceipt(requestKey: String, expectedTitle: String? = null, expectedSha256: String? = null,
        expectedRouteId: String? = null, expectedVersionId: String? = null): PublicationReceipt {
        if (!PublicationWire.validId(requestKey) || expectedRouteId != null && !PublicationWire.validId(expectedRouteId) ||
            expectedVersionId != null && !PublicationWire.validId(expectedVersionId)) fail("invalid_publication")
        val (ticket, response) = authorized("/v1/publications/requests/$requestKey")
        val receipt = PublicationWire.receipt(json(response), requestKey, expectedTitle, expectedSha256, expectedRouteId, expectedVersionId)
        return synchronized(lock) { current(ticket); receipt }
    }

    /** Owner-only exact-version status, including historical non-hex request keys. Never changes content. */
    fun publicationVersion(expected: PublicationReceipt): PublicationReceipt {
        PublicationWire.validatedExpected(expected)
        val (ticket, response) = authorized("/v1/publications/versions/${expected.versionId}")
        val receipt = PublicationWire.boundReceipt(json(response), expected)
        return synchronized(lock) { current(ticket); receipt }
    }

    /** Explicit owner operation. A lost response is not proof of failure; read the exact version before retrying. */
    fun withdrawPublication(expected: PublicationReceipt, reason: String): PublicationReceipt {
        PublicationWire.validatedExpected(expected)
        val text = reason.trim()
        if (text.isBlank() || text.length > 1000) fail("invalid_publication")
        val body = JSONObject().put("reason", text).toString().toByteArray(Charsets.UTF_8)
        val (ticket, response) = authorized("/v1/publications/versions/${expected.versionId}/withdraw", method = "POST", body = body)
        val receipt = PublicationWire.boundReceipt(json(response), expected)
        return synchronized(lock) { current(ticket); receipt }
    }

    fun publications(limit: Int = 20, offset: Int = 0): List<PublicationReceipt> {
        if (limit !in 1..100 || offset < 0) fail("invalid_page")
        val (ticket, response) = authorized("/v1/publications?limit=$limit&offset=$offset")
        val value = json(response)
        keys(value, setOf("items"))
        val items = value.opt("items") as? JSONArray ?: fail("invalid_publication_response")
        if (items.length() > limit) fail("invalid_publication_response")
        val receipts = (0 until items.length()).map { PublicationWire.receipt(items.opt(it) as? JSONObject ?: fail("invalid_publication_response")) }
        return synchronized(lock) { current(ticket); Collections.unmodifiableList(receipts) }
    }

    fun adminCheck() {
        val (ticket, response) = authorized("/v1/admin/capabilities")
        val value = json(response)
        ModerationWire.keys(value, setOf("can_moderate"))
        if (value.opt("can_moderate") != true) fail("invalid_moderation_response")
        synchronized(lock) { current(ticket) }
    }

    fun moderationQueue(limit: Int = 1, offset: Int = 0): List<CommunityPreview> {
        if (limit !in 1..100 || offset < 0) fail("invalid_page")
        val (ticket, response) = authorized("/v1/admin/moderation?limit=$limit&offset=$offset")
        val value = json(response)
        keys(value, setOf("items"))
        val items = value.opt("items") as? JSONArray ?: fail("invalid_moderation_response")
        if (items.length() > limit) fail("invalid_moderation_response")
        val result = (0 until items.length()).map { previewObject(items.opt(it) as? JSONObject ?: fail("invalid_moderation_response"), setOf("pending")) }
        return synchronized(lock) { current(ticket); Collections.unmodifiableList(result) }
    }

    fun adminVersion(expected: CommunityPreview): CommunityPreview {
        ModerationWire.checkId(expected.versionId); ModerationWire.checkId(expected.routeId)
        val (ticket, response) = authorized("/v1/admin/versions/${expected.versionId}")
        val result = ModerationWire.bindVersion(previewObject(json(response), ModerationWire.versionStates), expected)
        return synchronized(lock) { current(ticket); result }
    }

    fun moderationCopy(expected: CommunityPreview): PublicationCopy {
        ModerationWire.checkId(expected.versionId); ModerationWire.checkId(expected.routeId)
        val (ticket, response) = authorized("/v1/admin/versions/${expected.versionId}/copy")
        val result = ModerationWire.copy(json(response), expected)
        return synchronized(lock) { current(ticket); result }
    }

    fun reviewVersion(expected: CommunityPreview, approve: Boolean, reason: String): CommunityPreview {
        ModerationWire.checkId(expected.versionId); ModerationWire.checkId(expected.routeId)
        if (expected.state != "pending") fail("invalid_moderation_request")
        val body = JSONObject().put("approve", approve).put("reason", ModerationWire.reason(reason)).toString().toByteArray(Charsets.UTF_8)
        val (ticket, _) = authorized("/v1/admin/versions/${expected.versionId}/review", method = "POST", body = body,
            maxRequestBytes = ModerationWire.TEXT_REQUEST_BYTES, expectedStatus = 204)
        val response = follow(ticket, "/v1/admin/versions/${expected.versionId}")
        val result = ModerationWire.bindVersion(previewObject(json(response), ModerationWire.versionStates), expected)
        return synchronized(lock) { current(ticket); result }
    }

    fun riskQueue(limit: Int = 20, offset: Int = 0): List<AdminRiskReport> {
        if (limit !in 1..100 || offset < 0) fail("invalid_page")
        val (ticket, response) = authorized("/v1/admin/reports?limit=$limit&offset=$offset")
        val value = json(response)
        keys(value, setOf("items"))
        val items = value.opt("items") as? JSONArray ?: fail("invalid_moderation_response")
        if (items.length() > limit) fail("invalid_moderation_response")
        val result = (0 until items.length()).map { ModerationWire.adminRisk(items.opt(it) as? JSONObject ?: fail("invalid_moderation_response"), false) }
        return synchronized(lock) { current(ticket); Collections.unmodifiableList(result) }
    }

    fun riskDetail(expected: AdminRiskReport): AdminRiskReport {
        ModerationWire.checkId(expected.id)
        val (ticket, response) = authorized("/v1/admin/reports/${expected.id}")
        val result = ModerationWire.bindReport(ModerationWire.adminRisk(json(response), true), expected)
        return synchronized(lock) { current(ticket); result }
    }

    fun resolveRisk(expected: AdminRiskReport, remove: Boolean, reason: String): AdminRiskReport {
        ModerationWire.checkId(expected.id)
        if (expected.state != "open") fail("invalid_moderation_request")
        val body = JSONObject().put("remove", remove).put("reason", ModerationWire.reason(reason)).toString().toByteArray(Charsets.UTF_8)
        val (ticket, _) = authorized("/v1/admin/reports/${expected.id}/resolve", method = "POST", body = body,
            maxRequestBytes = ModerationWire.TEXT_REQUEST_BYTES, expectedStatus = 204)
        val response = follow(ticket, "/v1/admin/reports/${expected.id}")
        val result = ModerationWire.bindReport(ModerationWire.adminRisk(json(response), true), expected)
        return synchronized(lock) { current(ticket); result }
    }

    fun reportVersion(preview: CommunityPreview, category: String, detail: String, reportId: String): MemberRiskReport {
        ModerationWire.checkId(preview.versionId); ModerationWire.checkId(reportId)
        if (preview.state != "published") fail("invalid_report")
        val text = ModerationWire.reportText(category, detail)
        val body = JSONObject().put("category", category).put("detail", text).put("report_id", reportId).toString().toByteArray(Charsets.UTF_8)
        val (ticket, response) = authorized("/v1/versions/${preview.versionId}/reports", method = "POST", body = body,
            maxRequestBytes = ModerationWire.TEXT_REQUEST_BYTES, expectedStatus = 201)
        val receipt = json(response)
        keys(receipt, setOf("report_id"))
        if (string(receipt, "report_id") != reportId) fail("invalid_moderation_response")
        val actual = follow(ticket, "/v1/reports/$reportId")
        val result = ModerationWire.member(json(actual), reportId, preview.versionId, category, text)
        return synchronized(lock) { current(ticket); result }
    }

    fun memberReports(limit: Int = 20, offset: Int = 0): List<MemberRiskReport> {
        if (limit !in 1..100 || offset < 0) fail("invalid_report")
        val (ticket, response) = authorized("/v1/reports?limit=$limit&offset=$offset")
        val value = json(response)
        keys(value, setOf("items"))
        val rows = value.opt("items") as? JSONArray ?: fail("invalid_moderation_response")
        if (rows.length() > limit) fail("invalid_moderation_response")
        val result = (0 until rows.length()).map {
            val row = rows.opt(it) as? JSONObject ?: fail("invalid_moderation_response")
            ModerationWire.member(row, string(row, "id"))
        }
        if (result.map { it.id }.distinct().size != result.size) fail("invalid_moderation_response")
        return synchronized(lock) { current(ticket); Collections.unmodifiableList(result) }
    }

    fun memberReport(reportId: String, expectedVersionId: String? = null, expectedCategory: String? = null,
        expectedDetail: String? = null): MemberRiskReport {
        ModerationWire.checkId(reportId)
        expectedVersionId?.let(ModerationWire::checkId)
        val (ticket, response) = authorized("/v1/reports/$reportId")
        val result = ModerationWire.member(json(response), reportId, expectedVersionId, expectedCategory, expectedDetail)
        return synchronized(lock) { current(ticket); result }
    }

    fun adminInvites(limit: Int = 20, offset: Int = 0): List<AdminInvite> {
        if (limit !in 1..100 || offset < 0) AccessWire.invalidRequest()
        val (ticket, response) = authorized("/v1/admin/invites?limit=$limit&offset=$offset")
        val value = json(response)
        AccessWire.keys(value, setOf("items"))
        val items = value.opt("items") as? JSONArray ?: fail("invalid_access_response")
        if (items.length() > limit) fail("invalid_access_response")
        val result = (0 until items.length()).map { AccessWire.invite(items.opt(it) as? JSONObject ?: fail("invalid_access_response")) }
        return synchronized(lock) { current(ticket); Collections.unmodifiableList(result) }
    }

    fun adminInvite(inviteId: String): AdminInvite {
        AccessWire.hash(inviteId)
        val (ticket, response) = authorized("/v1/admin/invites/$inviteId")
        val result = AccessWire.invite(json(response), inviteId)
        return synchronized(lock) { current(ticket); result }
    }

    fun createInvite(code: String, uses: Int, ttl: Int): AdminInvite {
        val hash = InviteCodes.hash(code)
        if (uses !in 1..100 || ttl !in 1..604800) AccessWire.invalidRequest()
        val body = JSONObject().put("invite_code", code).put("uses", uses).put("ttl", ttl).toString().toByteArray(Charsets.UTF_8)
        val (ticket, response) = authorized("/v1/admin/invites", method = "POST", body = body, expectedStatus = 201)
        val value = json(response)
        AccessWire.keys(value, setOf("invite_code"))
        if (value.opt("invite_code") != code) fail("invalid_access_response")
        val result = AccessWire.invite(json(follow(ticket, "/v1/admin/invites/$hash")), hash)
        return synchronized(lock) { current(ticket); result }
    }

    fun revokeInvite(expected: AdminInvite): AdminInvite {
        AccessWire.hash(expected.id)
        val (ticket, _) = authorized("/v1/admin/invites/${expected.id}/revoke", method = "POST",
            body = "{}".toByteArray(Charsets.UTF_8), expectedStatus = 204)
        val result = AccessWire.invite(json(follow(ticket, "/v1/admin/invites/${expected.id}")), expected.id)
        return synchronized(lock) { current(ticket); result }
    }

    fun adminUser(userId: String): AdminUser {
        AccessWire.id(userId)
        val (ticket, response) = authorized("/v1/admin/users/$userId")
        val result = AccessWire.user(json(response), userId)
        return synchronized(lock) { current(ticket); result }
    }

    fun restrictUser(expected: AdminUser, reason: String): AdminUser {
        AccessWire.id(expected.userId)
        val supplied = AccessWire.reason(reason)
        if (account()?.userId == expected.userId) AccessWire.invalidRequest()
        val body = JSONObject().put("reason", supplied).toString().toByteArray(Charsets.UTF_8)
        val (ticket, _) = authorized("/v1/admin/users/${expected.userId}/restrict", method = "POST", body = body, expectedStatus = 204)
        val result = AccessWire.user(json(follow(ticket, "/v1/admin/users/${expected.userId}")), expected.userId)
        return synchronized(lock) { current(ticket); result }
    }

    fun identityAudit(limit: Int = 20, offset: Int = 0): List<IdentityAuditEntry> {
        if (limit !in 1..100 || offset < 0) AccessWire.invalidRequest()
        val (ticket, response) = authorized("/v1/admin/identity-audit?limit=$limit&offset=$offset")
        val value = json(response)
        AccessWire.keys(value, setOf("items"))
        val items = value.opt("items") as? JSONArray ?: fail("invalid_access_response")
        if (items.length() > limit) fail("invalid_access_response")
        val result = (0 until items.length()).map { AccessWire.audit(items.opt(it) as? JSONObject ?: fail("invalid_access_response")) }
        if (result.zipWithNext().any { (first, second) -> first.id <= second.id }) fail("invalid_access_response")
        return synchronized(lock) { current(ticket); Collections.unmodifiableList(result) }
    }

    /** Continue a mutation's readback on its ORIGINAL identity; never capture the replacement account. */
    private fun follow(ticket: Ticket, path: String): CommunityResponse {
        synchronized(lock) { current(ticket) }
        val response = request("GET", path, ticket.session.token, null, JSON_MAX_BYTES)
        synchronized(lock) {
            current(ticket)
            if (response.status == 401) { clear(); fail("unauthorized") }
        }
        if (response.status != 200) statusFailure(response)
        return response
    }

    /** Linearizes the local import with logout/account switches. Never perform network I/O in [consume]. */
    fun <T> withCurrentDownload(download: VerifiedCommunityDownload, consume: () -> T): T = synchronized(lock) {
        expire()
        if (!download.belongsTo(owner) || download.generation != generation || session?.userId != download.userId) {
            fail("stale_request")
        }
        consume()
    }

    private fun authorized(path: String, maxBytes: Int = JSON_MAX_BYTES, method: String = "GET", body: ByteArray? = null,
        maxRequestBytes: Int = 4096, expectedStatus: Int = 200): Pair<Ticket, CommunityResponse> {
        val ticket = synchronized(lock) {
            expire()
            Ticket(generation, session ?: fail("unauthorized"))
        }
        val response = request(method, path, ticket.session.token, body, maxBytes, maxRequestBytes)
        synchronized(lock) {
            current(ticket)
            if (response.status == 401) { clear(); fail("unauthorized") }
        }
        if (response.status != expectedStatus) statusFailure(response)
        return ticket to response
    }

    private fun request(method: String, path: String, token: String?, body: ByteArray?, max: Int, maxRequestBytes: Int = 4096,
        readUnauthorizedBody: Boolean = false): CommunityResponse {
        val headers = linkedMapOf("Accept" to if (path.endsWith("/gpx")) "application/gpx+xml" else "application/json")
        if (body != null) headers["Content-Type"] = "application/json"
        if (token != null) headers["Authorization"] = "Bearer $token"
        if ((body?.size ?: 0) > maxRequestBytes) fail("request_size_limit")
        val response = try { transport.execute(CommunityRequest(origin.resolve(path), method, headers, body, max, maxRequestBytes, readUnauthorizedBody)) }
        catch (failure: CommunityException) { throw failure }
        catch (_: Exception) { fail("network_unavailable") }
        if (response.status == 401 && !readUnauthorizedBody) return CommunityResponse(401)
        if (response.body.size > max) fail("response_size_limit")
        if (response.status in 300..399) fail("redirect_rejected")
        return response
    }

    private fun current(ticket: Ticket) {
        expire()
        if (generation != ticket.generation || session !== ticket.session) fail("stale_request")
    }
    private fun expire() { if (session?.let { nowMillis() >= it.expiresAt } == true) clear() }
    private fun clear() { session = null; generation++ }

    private fun statusFailure(response: CommunityResponse): Nothing = fail(when (response.status) {
        401 -> "unauthorized"
        403 -> "forbidden"
        404 -> "not_found"
        429 -> "rate_limited"
        in 500..599 -> "service_unavailable"
        else -> "request_rejected"
    })

    companion object {
        const val GPX_MAX_BYTES = 1024 * 1024
        const val JSON_MAX_BYTES = 4 * 1024 * 1024
        private fun baseOrigin(value: String): URI {
            val uri = try { URI(value) } catch (_: Exception) { fail("invalid_base_url") }
            if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in setOf("", "/") ||
                uri.port !in -1..65535 || uri.port == 0) fail("invalid_base_url")
            return URI("https", null, uri.host, uri.port, "/", null, null)
        }
        private fun json(response: CommunityResponse): JSONObject {
            if (mediaType(response) != "application/json") fail("invalid_content_type")
            return try {
                val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(response.body)).toString()
                JSONObject(text)
            } catch (_: Exception) { fail("invalid_response") }
        }
        private fun mediaType(response: CommunityResponse): String? = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        private fun keys(json: JSONObject, expected: Set<String>) {
            if (json.keys().asSequence().toSet() != expected) fail("invalid_response")
        }
        private fun string(json: JSONObject, key: String): String = json.opt(key) as? String ?: fail("invalid_response")
        private fun integer(json: JSONObject, key: String): Long = (json.opt(key) as? Number)?.toString()?.toLongOrNull() ?: fail("invalid_response")
        private fun number(value: Any?): Double = (value as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: fail("invalid_response")
        private fun id(value: String) { if (!value.matches(Regex("[0-9a-f]{32}"))) fail("identity_mismatch") }
        private fun hash(value: String): Boolean = value.matches(Regex("[0-9a-f]{64}"))
        private fun previewObject(json: JSONObject, allowedStates: Set<String> = setOf("published")): CommunityPreview {
            keys(json, setOf("version_id", "route_id", "title", "sha256", "policy", "state", "point_count", "segment_count", "bounds", "profile"))
            val version = string(json, "version_id").also { id(it) }
            val route = string(json, "route_id").also { id(it) }
            val title = string(json, "title")
            val sha = string(json, "sha256")
            val policy = string(json, "policy")
            val state = string(json, "state")
            val count = integer(json, "point_count")
            val segments = integer(json, "segment_count")
            if (title.isBlank() || title.length > 120 || !hash(sha) || policy.isBlank() || policy.length > 100 ||
                state !in allowedStates || count !in 2L..20_000L || segments !in 1L..10_000L) fail("invalid_preview")
            val rawBounds = json.opt("bounds") as? JSONArray ?: fail("invalid_preview")
            if (rawBounds.length() != 4) fail("invalid_preview")
            val bounds = (0..3).map { number(rawBounds.opt(it)) }
            if (bounds[0] !in -90.0..90.0 || bounds[2] !in bounds[0]..90.0 || bounds[1] !in -180.0..180.0 ||
                bounds[3] !in bounds[1]..180.0) fail("invalid_preview")
            val raw = json.opt("profile") as? JSONArray ?: fail("invalid_preview")
            if (raw.length().toLong() != segments) fail("invalid_preview")
            var actualCount = 0
            val profile = (0 until raw.length()).map { index ->
                val segment = raw.opt(index) as? JSONArray ?: fail("invalid_preview")
                if (segment.length() < 2 || segment.length() > 20_000 - actualCount) fail("invalid_preview")
                actualCount += segment.length()
                Collections.unmodifiableList((0 until segment.length()).map { pointIndex ->
                    val point = segment.opt(pointIndex) as? JSONArray ?: fail("invalid_preview")
                    if (point.length() != 3) fail("invalid_preview")
                    val lat = number(point.opt(0)); val lon = number(point.opt(1))
                    if (lat !in bounds[0]..bounds[2] || lon !in bounds[1]..bounds[3]) fail("invalid_preview")
                    CommunityPoint(lat, lon, if (point.isNull(2)) null else number(point.opt(2)))
                })
            }
            if (actualCount.toLong() != count) fail("invalid_preview")
            return CommunityPreview(version, route, title, sha, policy, state, count.toInt(), segments.toInt(),
                Collections.unmodifiableList(bounds), Collections.unmodifiableList(profile))
        }
        private fun fail(code: String): Nothing = throw CommunityException(code)
    }
}
