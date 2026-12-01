package com.example.shanji.dev.data

import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.GpxImporter
import com.example.shanji.dev.domain.track.sha256
import java.time.Clock
import java.util.UUID

data class CommunityRouteSource(val routeId: String, val versionId: String, val sha256: String, val downloadedAtMs: Long)
const val PERSONAL_ROUTE_GPX_MAX_BYTES = 1024 * 1024 // Leave room for metadata in Android's CursorWindow.

/** Independent route library; importing a route never creates a hiking activity. */
class PersonalRouteRepository(private val db: ImportDatabase, private val clock: Clock = Clock.systemUTC()) {
    private val dao get() = db.personalRoutes()
    private fun normalizedTitle(value: String): String = value.trim().also { require(it.isNotEmpty() && it.length <= 120) }
    private fun validated(bytes: ByteArray): Pair<ByteArray, String> {
        require(bytes.isNotEmpty() && bytes.size <= PERSONAL_ROUTE_GPX_MAX_BYTES) { "Route GPX exceeds 1 MiB limit" }
        val copy = bytes.copyOf()
        GpxImporter().parse(copy.inputStream(), CoordinateSystem.WGS84)
        return copy to sha256(copy)
    }

    fun importValidatedGpx(bytes: ByteArray, title: String, source: CommunityRouteSource? = null): PersonalRouteRow {
        val name = normalizedTitle(title)
        val (content, hash) = validated(bytes)
        source?.let {
            require(it.routeId.isNotBlank() && it.versionId.isNotBlank() && it.downloadedAtMs >= 0)
            require(it.sha256.matches(Regex("[0-9a-f]{64}")) && it.sha256 == hash)
        }
        var result: PersonalRouteRow? = null
        db.runInTransaction {
            val previous = source?.let { dao.source(it.routeId, it.versionId) }
            if (previous != null) {
                check(previous.sourceSha256 == hash) { "Immutable source version changed" }
                result = previous
            } else {
                val now = clock.millis()
                result = PersonalRouteRow(UUID.randomUUID().toString(), name, 1, content, hash, now, now,
                    source?.routeId, source?.versionId, source?.sha256, source?.downloadedAtMs)
                dao.insert(checkNotNull(result))
            }
        }
        return checkNotNull(result)
    }

    fun get(id: String): PersonalRouteRow? = dao.get(id)
    fun list(): List<PersonalRouteRow> = dao.list()
    fun snapshot(sessionId: String): ActivityRouteSnapshotRow? = dao.snapshot(sessionId)

    /** Explicit replacement of an exact saved row; remote provenance and old snapshots stay intact. */
    fun replace(expected: PersonalRouteRow, bytes: ByteArray): PersonalRouteRow {
        val (content, hash) = validated(bytes)
        var result: PersonalRouteRow? = null
        db.runInTransaction {
            val current = checkNotNull(dao.get(expected.id))
            check(current.copy(gpxBytes = expected.gpxBytes) == expected &&
                current.gpxBytes.contentEquals(expected.gpxBytes)) { "Route changed" }
            check(sha256(current.gpxBytes) == current.sha256) { "Route integrity failure" }
            if (!current.gpxBytes.contentEquals(content)) {
                check(current.revision < Long.MAX_VALUE && current.updatedAtMs < Long.MAX_VALUE)
                check(dao.edit(current.id, current.revision, current.title, content, hash,
                    maxOf(clock.millis(), current.updatedAtMs + 1)) == 1)
            }
            result = dao.get(current.id)
        }
        return checkNotNull(result)
    }

    fun edit(id: String, expectedRevision: Long, bytes: ByteArray, title: String): PersonalRouteRow {
        val name = normalizedTitle(title)
        val (content, hash) = validated(bytes)
        var result: PersonalRouteRow? = null
        db.runInTransaction {
            check(dao.edit(id, expectedRevision, name, content, hash, clock.millis()) == 1) { "Missing route or stale revision" }
            result = dao.get(id)
        }
        return checkNotNull(result)
    }

    /** Metadata only: content revision and previously captured snapshots remain unchanged. */
    fun rename(expected: PersonalRouteRow, title: String): PersonalRouteRow {
        val name = normalizedTitle(title)
        var result: PersonalRouteRow? = null
        db.runInTransaction {
            val current = checkNotNull(dao.get(expected.id))
            check(current.copy(gpxBytes = expected.gpxBytes) == expected &&
                current.gpxBytes.contentEquals(expected.gpxBytes)) { "Route changed" }
            if (name != current.title) {
                check(dao.rename(current.id, current.revision, current.title, current.updatedAtMs,
                    name, maxOf(clock.millis(), current.updatedAtMs + 1)) == 1)
            }
            result = dao.get(expected.id)
        }
        return checkNotNull(result)
    }

    /** An exact copy of the selected saved version; never regenerates GPX metadata. */
    fun exportBytes(expected: PersonalRouteRow): ByteArray {
        var result: ByteArray? = null
        db.runInTransaction {
            val current = checkNotNull(dao.get(expected.id))
            check(current.copy(gpxBytes = expected.gpxBytes) == expected &&
                current.gpxBytes.contentEquals(expected.gpxBytes)) { "Route changed" }
            check(sha256(current.gpxBytes) == current.sha256) { "Route integrity failure" }
            result = validated(current.gpxBytes).first
        }
        return checkNotNull(result)
    }

    /** Exports the completed activity's immutable departure reference, never its current route. */
    fun exportReferenceBytes(expected: ActivityRouteSnapshotRow): ByteArray {
        var result: ByteArray? = null
        db.runInTransaction {
            check(expected.sessionId.isNotBlank()) { "Missing activity identity" }
            check(db.imports().activityOrNull(expected.sessionId)?.state == "completed") { "Missing completed activity" }
            val current = checkNotNull(dao.snapshot(expected.sessionId)) { "Missing reference snapshot" }
            check(current.copy(gpxBytes = expected.gpxBytes) == expected) { "Reference snapshot changed" }
            check(current.referenceState == "referenced" && current.capturedAtMs >= 0 &&
                !current.routeId.isNullOrBlank() && !current.title.isNullOrBlank() &&
                current.title.length <= 120 && current.localRevision != null && current.localRevision >= 1 &&
                current.sha256?.matches(Regex("[0-9a-f]{64}")) == true) { "Incomplete reference snapshot" }
            val bytes = checkNotNull(current.gpxBytes) { "Missing reference GPX" }
            check(expected.gpxBytes?.let(bytes::contentEquals) == true) { "Reference snapshot changed" }
            check(sha256(bytes) == current.sha256) { "Reference integrity failure" }
            result = validated(bytes).first
        }
        return checkNotNull(result)
    }

    /** Delete only the exact row the user confirmed, including metadata-only changes. */
    fun delete(expected: PersonalRouteRow) {
        db.runInTransaction {
            val current = checkNotNull(dao.get(expected.id))
            check(current.copy(gpxBytes = expected.gpxBytes) == expected &&
                current.gpxBytes.contentEquals(expected.gpxBytes)) { "Route changed" }
            check(dao.delete(current.id, current.revision) == 1) { "Missing route or stale revision" }
        }
    }

    fun delete(id: String, expectedRevision: Long) {
        db.runInTransaction {
            check(dao.delete(id, expectedRevision) == 1) { "Missing route or stale revision" }
        }
    }

    /** Caller must insert its active session in this SAME transaction. No row means historical unknown. */
    fun captureInTransaction(sessionId: String, routeId: String?, expectedRevision: Long?): ActivityRouteSnapshotRow {
        check(db.inTransaction()) { "Snapshot requires session transaction" }
        require(sessionId.isNotBlank())
        val snapshot = if (routeId == null) {
            require(expectedRevision == null)
            ActivityRouteSnapshotRow(sessionId, "none", clock.millis())
        } else {
            val route = checkNotNull(dao.get(routeId)) { "Missing route" }
            check(route.revision == expectedRevision) { "Stale route revision" }
            check(sha256(route.gpxBytes) == route.sha256) { "Route integrity failure" }
            ActivityRouteSnapshotRow(sessionId, "referenced", clock.millis(), route.id, route.title,
                route.revision, route.gpxBytes.copyOf(), route.sha256, route.sourceRouteId,
                route.sourceVersionId, route.sourceSha256)
        }
        dao.insertSnapshot(snapshot)
        return snapshot
    }
}
