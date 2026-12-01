package com.example.shanji.dev.community

import java.util.Base64
import org.json.JSONObject

data class PublicationReceipt(val requestKey: String, val versionId: String, val routeId: String,
    val title: String, val sha256: String, val policy: String, val state: String)

internal object PublicationWire {
    const val POLICY = "gpx-whitelist-v2"
    const val MAX_REQUEST_BYTES = 1536 * 1024
    fun validId(value: String) = value.matches(Regex("[0-9a-f]{32}"))
    private fun string(json: JSONObject, key: String): String = json.opt(key) as? String ?: fail()
    private fun keys(json: JSONObject, expected: Set<String>) {
        if (json.keys().asSequence().toSet() != expected) fail()
    }
    fun receipt(json: JSONObject, key: String? = null, title: String? = null, hash: String? = null,
        routeId: String? = null, versionId: String? = null): PublicationReceipt {
        keys(json, setOf("request_key", "version_id", "route_id", "title", "sha256", "policy", "state"))
        val result = PublicationReceipt(string(json, "request_key"), string(json, "version_id"), string(json, "route_id"),
            string(json, "title"), string(json, "sha256"), string(json, "policy"), string(json, "state"))
        if (result.requestKey.isBlank() || result.requestKey.length > 128 || !validId(result.versionId) || !validId(result.routeId) ||
            result.title.isBlank() || result.title.length > 120 || !result.sha256.matches(Regex("[0-9a-f]{64}")) ||
            result.policy != POLICY || result.state !in setOf("pending", "published", "rejected", "withdrawn", "removed") ||
            key != null && key != result.requestKey || title != null && title != result.title || hash != null && hash != result.sha256 ||
            routeId != null && routeId != result.routeId || versionId != null && versionId != result.versionId
        ) fail()
        return result
    }
    fun validatedExpected(value: PublicationReceipt): PublicationReceipt = receipt(JSONObject()
        .put("request_key", value.requestKey).put("version_id", value.versionId).put("route_id", value.routeId)
        .put("title", value.title).put("sha256", value.sha256).put("policy", value.policy).put("state", value.state))

    fun boundReceipt(json: JSONObject, expected: PublicationReceipt): PublicationReceipt = receipt(json,
        expected.requestKey, expected.title, expected.sha256, expected.routeId, expected.versionId)
    fun copy(json: JSONObject): PublicationCopy {
        keys(json, setOf("gpx_base64", "sha256", "policy", "point_count", "segment_count"))
        if (string(json, "policy") != POLICY) fail()
        val encoded = string(json, "gpx_base64")
        if (encoded.length > 4 * ((CommunityClient.GPX_MAX_BYTES + 2) / 3)) fail()
        val bytes = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { fail() }
        if (Base64.getEncoder().encodeToString(bytes) != encoded) fail()
        val copy = try { PublicationCopies.verifiedServerCopy(bytes, string(json, "sha256")) }
            catch (_: Exception) { fail() }
        if ((json.opt("point_count") as? Number)?.toString() != copy.pointCount.toString() ||
            (json.opt("segment_count") as? Number)?.toString() != copy.segmentCount.toString()) fail()
        return copy
    }
    private fun fail(): Nothing = throw CommunityException("invalid_publication_response")
}
