package com.example.shanji.dev.community

import org.json.JSONObject

data class AdminRiskReport(val id: String, val reporter: String, val versionId: String, val category: String,
    val detail: String, val state: String, val reason: String?, val resolution: String?) {
    override fun toString(): String = "AdminRiskReport(state=$state, private content redacted)"
}
data class MemberRiskReport(val id: String, val versionId: String, val category: String, val detail: String, val state: String) {
    override fun toString(): String = "MemberRiskReport(state=$state, private content redacted)"
}

internal object ModerationWire {
    const val TEXT_REQUEST_BYTES = 16 * 1024
    val categories = setOf("privacy", "copyright", "danger", "misleading")
    val versionStates = setOf("pending", "published", "rejected", "withdrawn", "removed")
    fun string(value: JSONObject, name: String): String = value.opt(name) as? String ?: fail()
    fun keys(value: JSONObject, expected: Set<String>) { if (value.keys().asSequence().toSet() != expected) fail() }
    fun checkId(value: String) { if (!PublicationWire.validId(value)) throw CommunityException("invalid_moderation_request") }
    fun reason(value: String): String = value.trim().also {
        if (it.isBlank() || it.length > 1000) throw CommunityException("invalid_moderation_request")
    }
    fun reportText(category: String, detail: String): String = detail.trim().also {
        if (category !in categories || it.isBlank() || it.length > 2000) throw CommunityException("invalid_report")
    }
    fun bindVersion(actual: CommunityPreview, expected: CommunityPreview): CommunityPreview {
        if (actual.copy(state = expected.state) != expected) fail()
        return actual
    }
    fun copy(value: JSONObject, expected: CommunityPreview): PublicationCopy {
        keys(value, setOf("gpx_base64", "sha256", "policy", "point_count", "segment_count", "version_id", "route_id", "title", "state"))
        if (string(value, "version_id") != expected.versionId || string(value, "route_id") != expected.routeId ||
            string(value, "title") != expected.title || string(value, "state") != expected.state ||
            string(value, "sha256") != expected.sha256 || string(value, "policy") != expected.policy) fail()
        val payload = JSONObject()
        for (key in listOf("gpx_base64", "sha256", "policy", "point_count", "segment_count")) payload.put(key, value.get(key))
        val copy = PublicationWire.copy(payload)
        if (copy.pointCount != expected.pointCount || copy.segmentCount != expected.segmentCount) fail()
        return copy
    }
    fun adminRisk(value: JSONObject, detailed: Boolean): AdminRiskReport {
        val fields = setOf("id", "reporter", "version_id", "category", "detail", "state", "reason")
        keys(value, if (detailed) fields + "remove" else fields)
        val reason = nullableString(value, "reason")
        val resolution = if (!detailed || value.isNull("remove")) null else when (value.opt("remove")) {
            true -> "remove"
            false -> "dismiss"
            else -> fail()
        }
        val result = AdminRiskReport(string(value, "id"), string(value, "reporter"), string(value, "version_id"),
            string(value, "category"), string(value, "detail"), string(value, "state"), reason, resolution)
        if (!PublicationWire.validId(result.reporter)) fail()
        reportIdentity(result.id, result.versionId, result.category, result.detail, result.state)
        if (!detailed && result.state != "open" || result.state == "open" && (reason != null || resolution != null) ||
            result.state == "resolved" && (reason.isNullOrBlank() || reason.length > 1000)) fail()
        return result
    }
    fun bindReport(actual: AdminRiskReport, expected: AdminRiskReport): AdminRiskReport {
        if (actual.id != expected.id || actual.reporter != expected.reporter || actual.versionId != expected.versionId ||
            actual.category != expected.category || actual.detail != expected.detail) fail()
        return actual
    }
    fun member(value: JSONObject, id: String, versionId: String? = null, category: String? = null, detail: String? = null): MemberRiskReport {
        keys(value, setOf("id", "version_id", "category", "detail", "state"))
        val result = MemberRiskReport(string(value, "id"), string(value, "version_id"), string(value, "category"),
            string(value, "detail"), string(value, "state"))
        reportIdentity(result.id, result.versionId, result.category, result.detail, result.state)
        if (id != result.id || versionId != null && versionId != result.versionId || category != null && category != result.category ||
            detail != null && detail.trim() != result.detail) fail()
        return result
    }
    private fun reportIdentity(id: String, version: String, category: String, detail: String, state: String) {
        if (!PublicationWire.validId(id) || !PublicationWire.validId(version) || category !in categories ||
            detail.isBlank() || detail.length > 2000 || state !in setOf("open", "resolved")) fail()
    }
    private fun nullableString(value: JSONObject, name: String): String? = when (val raw = value.opt(name)) {
        JSONObject.NULL -> null
        is String -> raw
        else -> fail()
    }
    private fun fail(): Nothing = throw CommunityException("invalid_moderation_response")
}
