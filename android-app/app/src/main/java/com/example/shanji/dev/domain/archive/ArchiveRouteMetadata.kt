package com.example.shanji.dev.domain.archive

import java.util.UUID

data class ArchivePersonalRoute(
    val id: String,
    val title: String,
    val revision: Long,
    val sha256: String,
    val byteSize: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val sourceRouteId: String? = null,
    val sourceVersionId: String? = null,
    val sourceSha256: String? = null,
    val downloadedAtMs: Long? = null,
)

data class ArchiveRouteReference(
    val sessionId: String,
    val referenceState: String,
    val capturedAtMs: Long,
    val routeId: String? = null,
    val title: String? = null,
    val localRevision: Long? = null,
    val sha256: String? = null,
    val byteSize: Long? = null,
    val sourceRouteId: String? = null,
    val sourceVersionId: String? = null,
    val sourceSha256: String? = null,
)

/** Shared metadata rules for archive IO; a reference need not have a surviving personal route. */
object ArchiveRouteMetadata {
    const val MAX_GPX_BYTES = 1024L * 1024
    fun validate(manifest: PersonalArchiveManifest) {
        val routeIds = HashSet<String>()
        manifest.routes.forEach { route ->
            if (!uuid(route.id) || !routeIds.add(route.id)) fail("INVALID_OR_DUPLICATE_ROUTE_ID")
            if (!title(route.title) || route.revision < 1 || !hash(route.sha256) ||
                route.byteSize !in 1..MAX_GPX_BYTES || route.createdAtMs < 0 || route.updatedAtMs < route.createdAtMs
            ) fail("INVALID_ROUTE_METADATA")
            source(route.sourceRouteId, route.sourceVersionId, route.sourceSha256)
            if (route.sourceRouteId == null && route.downloadedAtMs != null ||
                route.sourceRouteId != null && (route.downloadedAtMs == null || route.downloadedAtMs < 0)
            ) fail("INVALID_ROUTE_SOURCE")
        }
        val activities = manifest.activities.map { it.activityId }.toSet()
        val sessions = HashSet<String>()
        manifest.references.forEach { ref ->
            if (!uuid(ref.sessionId) || !sessions.add(ref.sessionId) || ref.sessionId !in activities) {
                fail("INVALID_OR_DUPLICATE_REFERENCE_ID")
            }
            if (ref.capturedAtMs < 0) fail("INVALID_REFERENCE_METADATA")
            when (ref.referenceState) {
                "none" -> if (ref.routeId != null || ref.title != null || ref.localRevision != null ||
                    ref.sha256 != null || ref.byteSize != null || ref.sourceRouteId != null ||
                    ref.sourceVersionId != null || ref.sourceSha256 != null
                ) fail("INVALID_EMPTY_REFERENCE")
                "referenced" -> {
                    if (ref.routeId == null || !uuid(ref.routeId) || ref.title == null || !title(ref.title) ||
                        ref.localRevision == null || ref.localRevision < 1 || ref.sha256 == null || !hash(ref.sha256) ||
                        ref.byteSize == null || ref.byteSize !in 1..MAX_GPX_BYTES
                    ) fail("INVALID_REFERENCE_METADATA")
                    source(ref.sourceRouteId, ref.sourceVersionId, ref.sourceSha256)
                }
                else -> fail("INVALID_REFERENCE_STATE")
            }
        }
    }

    private fun source(route: String?, version: String?, sha: String?) {
        if (route == null && version == null && sha == null) return
        if (route.isNullOrBlank() || version.isNullOrBlank() || sha == null || !hash(sha)) fail("INVALID_ROUTE_SOURCE")
    }
    private fun title(value: String): Boolean = value.isNotBlank() && value.length <= 120
    private fun uuid(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    private fun hash(value: String): Boolean = value.matches(Regex("[0-9a-f]{64}"))
    private fun fail(reason: String): Nothing = throw PersonalArchiveException(reason)
}
