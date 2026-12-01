package com.example.shanji.dev.data

import com.example.shanji.dev.domain.archive.ArchiveReadFile
import com.example.shanji.dev.domain.archive.ValidatedPersonalArchive
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.GpxImporter
import com.example.shanji.dev.domain.track.sha256
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Collections

/** Private preview state owns its byte arrays; none are exposed through the confirmable preview. */
internal class ArchiveRouteRestorePlan(
    private val db: ImportDatabase,
    private val archive: ValidatedPersonalArchive,
    addedActivityIds: Set<String>,
) {
    private val dao get() = db.personalRoutes()
    private val expectedIds = LinkedHashMap<String, PersonalRouteRow?>()
    private val expectedSources = LinkedHashMap<Pair<String, String>, PersonalRouteRow?>()
    private val payloads = LinkedHashMap<ArchiveReadFile, ByteArray>()
    private val routes = ArrayList<PersonalRouteRow>()
    private val references = ArrayList<ActivityRouteSnapshotRow>()
    private val decisions = ArrayList<ArchiveRouteRestoreDecision>()
    val routeDecisions: List<ArchiveRouteRestoreDecision>
        get() = Collections.unmodifiableList(ArrayList(decisions))
    var existingRoutes = 0; private set
    var conflictingRoutes = 0; private set
    val routesToAdd get() = routes.size
    val referencesToAdd get() = references.size

    init {
        val claimedSources = HashSet<Pair<String, String>>()
        for (route in archive.manifest.routes) {
            val file = archive.files.single { it.kind == "route" && it.id == route.id }
            val bytes = payload(file, route.sha256, route.byteSize)
            val row = PersonalRouteRow(route.id, route.title, route.revision, bytes, route.sha256,
                route.createdAtMs, route.updatedAtMs, route.sourceRouteId, route.sourceVersionId,
                route.sourceSha256, route.downloadedAtMs)
            val old = dao.get(row.id)
            expectedIds[row.id] = old
            val source = row.sourceRouteId?.let { it to checkNotNull(row.sourceVersionId) }
            val sourceOwner = source?.let { key -> dao.source(key.first, key.second).also { expectedSources[key] = it } }
            val outcome = when {
                old != null && sameRoute(old, row) -> ArchiveRouteRestoreOutcome.EXISTING
                old != null -> ArchiveRouteRestoreOutcome.ID_CONFLICT
                sourceOwner != null -> ArchiveRouteRestoreOutcome.SOURCE_CONFLICT
                source != null && !claimedSources.add(source) -> ArchiveRouteRestoreOutcome.DUPLICATE_SOURCE
                else -> ArchiveRouteRestoreOutcome.ADD
            }
            when (outcome) {
                ArchiveRouteRestoreOutcome.EXISTING -> existingRoutes++
                ArchiveRouteRestoreOutcome.ADD -> routes += row
                else -> conflictingRoutes++
            }
            decisions += ArchiveRouteRestoreDecision(row.id, row.title, row.revision, outcome)
        }
        for (reference in archive.manifest.references) {
            val bytes = if (reference.referenceState == "referenced") {
                val file = archive.files.single { it.kind == "reference" && it.id == reference.sessionId }
                payload(file, checkNotNull(reference.sha256), checkNotNull(reference.byteSize))
            } else null
            if (reference.sessionId !in addedActivityIds) continue
            references += ActivityRouteSnapshotRow(reference.sessionId, reference.referenceState,
                reference.capturedAtMs, reference.routeId, reference.title, reference.localRevision,
                bytes, reference.sha256, reference.sourceRouteId, reference.sourceVersionId, reference.sourceSha256)
        }
    }

    private fun payload(file: ArchiveReadFile, hash: String, size: Long): ByteArray {
        check(size in 1..PERSONAL_ROUTE_GPX_MAX_BYTES.toLong()) { "Route payload size unsupported" }
        check(file.sha256 == hash && file.byteSize == size) { "Route payload identity mismatch" }
        val bytes = archive.openStream(file.entryPath).use { input ->
            val data = boundedRead(input, size.toInt())
            check(data.size.toLong() == size) { "Route payload size mismatch" }
            data
        }
        check(sha256(bytes) == hash) { "Route payload hash mismatch" }
        GpxImporter().parse(bytes.inputStream(), CoordinateSystem.WGS84)
        payloads[file] = bytes
        return bytes
    }

    fun checkCurrent() {
        for ((id, expected) in expectedIds) {
            val current = dao.get(id)
            if (!sameNullable(current, expected)) throw PersonalArchiveRestoreException("PREVIEW_STALE")
        }
        for ((key, expected) in expectedSources) {
            if (!sameNullable(dao.source(key.first, key.second), expected)) throw PersonalArchiveRestoreException("PREVIEW_STALE")
        }
        references.forEach {
            if (dao.snapshot(it.sessionId) != null || db.sessions().session(it.sessionId) != null)
                throw PersonalArchiveRestoreException("PREVIEW_STALE", it.sessionId)
        }
        // Recheck staging at commit too; an altered private staging file never gets silently trusted.
        for ((file, bytes) in payloads) {
            val current = archive.openStream(file.entryPath).use { boundedRead(it, bytes.size) }
            if (!current.contentEquals(bytes) || sha256(bytes) != file.sha256)
                throw PersonalArchiveRestoreException("RESTORE_ROUTE_STAGING_MISMATCH")
        }
    }

    fun insert() {
        check(db.inTransaction())
        routes.forEach(dao::insert)
        references.forEach(dao::insertSnapshot)
    }

    private fun sameNullable(a: PersonalRouteRow?, b: PersonalRouteRow?): Boolean =
        if (a == null || b == null) a == null && b == null else sameRoute(a, b)
    private fun sameRoute(a: PersonalRouteRow, b: PersonalRouteRow): Boolean =
        a.copy(gpxBytes = EMPTY) == b.copy(gpxBytes = EMPTY) && a.gpxBytes.contentEquals(b.gpxBytes)

    private fun boundedRead(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
            if (count < 0) break
            if (count == 0) continue
            output.write(buffer, 0, count)
            if (output.size() > limit) break
        }
        return output.toByteArray()
    }

    companion object { private val EMPTY = byteArrayOf() }
}
