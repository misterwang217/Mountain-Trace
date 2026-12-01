package com.example.shanji.dev.data

import com.example.shanji.dev.domain.archive.ArchiveActivitySnapshot
import com.example.shanji.dev.domain.archive.ArchiveFileSnapshot
import com.example.shanji.dev.domain.archive.ArchivePersonalRoute
import com.example.shanji.dev.domain.archive.ArchiveRouteReference
import com.example.shanji.dev.domain.archive.PersonalArchiveManifest
import com.example.shanji.dev.domain.archive.PersonalArchiveWriter
import java.io.File
import java.io.FileNotFoundException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import com.example.shanji.dev.domain.track.CoordinateSystem
import com.example.shanji.dev.domain.track.GpxImporter

class PersonalArchiveExportException(
    val reasonCode: String,
    val activityId: String? = null,
    val photoId: String? = null,
    cause: Throwable? = null,
) : IllegalStateException(reasonCode, cause)

data class PersonalArchiveArtifact internal constructor(
    val file: File,
    val displayName: String,
    val byteSize: Long,
    val sha256: String,
)

/**
 * Creates a verified archive of completed personal activities. Pass app-private cacheDir as
 * [cacheDirectory]. Run creation and cleanup on a worker thread; source data is read-only.
 */
class PersonalArchiveRepository(
    private val db: ImportDatabase,
    private val trackFiles: PrivateTrackFiles,
    private val photoFiles: ActivityPhotoFiles,
    cacheDirectory: File,
    private val clock: Clock = Clock.systemUTC(),
) {
    companion object {
        private val ARCHIVE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        private val PHOTO_EXTENSIONS = mapOf("image/jpeg" to "jpg", "image/png" to "png", "image/webp" to "webp")
        private val EMPTY_PAYLOAD = byteArrayOf()
    }

    private val privateCacheDirectory = cacheDirectory
    private val temporaryDirectory = File(privateCacheDirectory, "personal-archives")
    private val ownedArtifacts = ConcurrentHashMap<String, PersonalArchiveArtifact>()

    @Synchronized
    fun createPersonalArchive(): PersonalArchiveArtifact = createArchive(routesOnly = false)

    /** Reads only personal routes; no activities, photos or activity reference snapshots are queried. */
    @Synchronized
    fun createRouteLibraryArchive(): PersonalArchiveArtifact = createArchive(routesOnly = true)

    /** Captures the exact selected rows; unrelated routes and activity data are not read. */
    @Synchronized
    fun createSelectedRouteArchive(expected: List<PersonalRouteRow>): PersonalArchiveArtifact {
        val frozen = expected.map { it.copy(gpxBytes = it.gpxBytes.copyOf()) }
        if (frozen.isEmpty() || frozen.map { it.id }.toSet().size != frozen.size) {
            throw PersonalArchiveExportException("INVALID_ROUTE_SELECTION")
        }
        return createArchive(routesOnly = true, selectedRoutes = frozen)
    }

    private fun createArchive(routesOnly: Boolean, selectedRoutes: List<PersonalRouteRow>? = null): PersonalArchiveArtifact {
        val databaseSnapshot = readDatabaseSnapshot(routesOnly, selectedRoutes)
        if (routesOnly && databaseSnapshot.routes.isEmpty()) throw PersonalArchiveExportException("NO_PERSONAL_ROUTES")
        val manifestAndFiles = verifyAndBuildWriterInput(databaseSnapshot)
        if (!sameSnapshot(readDatabaseSnapshot(routesOnly, selectedRoutes), databaseSnapshot)) throw PersonalArchiveExportException("DATA_CHANGED")

        if (!temporaryDirectory.isDirectory && !temporaryDirectory.mkdirs() && !temporaryDirectory.isDirectory) {
            throw PersonalArchiveExportException("TEMP_STORAGE_UNAVAILABLE")
        }
        val expectedDirectory = runCatching {
            privateCacheDirectory.canonicalFile.toPath().resolve("personal-archives").normalize()
        }.getOrNull()
        val actualDirectory = runCatching { temporaryDirectory.canonicalFile.toPath() }.getOrNull()
        if (expectedDirectory == null || actualDirectory != expectedDirectory) {
            throw PersonalArchiveExportException("TEMP_STORAGE_UNAVAILABLE")
        }
        val prefix = when {
            selectedRoutes != null -> "shanji-selected-routes-"
            routesOnly -> "shanji-routes-"
            else -> "shanji-personal-"
        }
        val target = try { File.createTempFile(prefix, ".zip", temporaryDirectory) }
            catch (failure: IOException) { throw PersonalArchiveExportException("TEMP_STORAGE_UNAVAILABLE", cause = failure) }
        try {
            FileOutputStream(target).use { output ->
                PersonalArchiveWriter.write(output, manifestAndFiles.first, manifestAndFiles.second)
            }
            if (!target.isFile || target.length() <= 0L) throw PersonalArchiveExportException("ARCHIVE_EMPTY")
            if (!sameSnapshot(readDatabaseSnapshot(routesOnly, selectedRoutes), databaseSnapshot)) throw PersonalArchiveExportException("DATA_CHANGED")
            val digest = sha256(target)
            val exportedAt = manifestAndFiles.first.exportedAtEpochMillis
            val artifact = PersonalArchiveArtifact(target, "${prefix}${ARCHIVE_TIME.format(Instant.ofEpochMilli(exportedAt))}.zip",
                target.length(), digest)
            ownedArtifacts[target.canonicalPath] = artifact
            return artifact
        } catch (failure: Exception) {
            // target was created exclusively above; never scan or delete any other cache file.
            if (!target.delete() && target.exists()) failure.addSuppressed(IOException("ARCHIVE_TEMP_CLEANUP_FAILED"))
            if (failure is PersonalArchiveExportException) throw failure
            val sourceFailure = runCatching { verifyAndBuildWriterInput(databaseSnapshot) }.exceptionOrNull()
            if (sourceFailure is PersonalArchiveExportException) throw sourceFailure
            val code = (failure as? com.example.shanji.dev.domain.archive.PersonalArchiveException)
                ?.reasonCode?.let { "ARCHIVE_WRITER_$it" } ?: "ARCHIVE_WRITE_FAILED"
            throw PersonalArchiveExportException(code, cause = failure)
        }
    }

    /** Idempotent; only artifacts returned by this instance can be removed. */
    @Synchronized
    fun deleteTemporaryArchive(artifact: PersonalArchiveArtifact): Boolean {
        val canonicalPath = runCatching { artifact.file.canonicalPath }.getOrNull() ?: return false
        if (ownedArtifacts[canonicalPath] != artifact) return false
        if (!artifact.file.exists()) return true
        if (!artifact.file.isFile || artifact.file.length() != artifact.byteSize) return false
        val matches = runCatching { sha256(artifact.file) == artifact.sha256 }.getOrDefault(false)
        return matches && artifact.file.delete()
    }

    private data class DatabaseArchiveRows(val activities: List<ActivityArchiveRows>,
        val routes: List<PersonalRouteRow>, val references: List<ActivityRouteSnapshotRow>)

    private fun sameRoute(a: PersonalRouteRow, b: PersonalRouteRow): Boolean =
        a.copy(gpxBytes = EMPTY_PAYLOAD) == b.copy(gpxBytes = EMPTY_PAYLOAD) && a.gpxBytes.contentEquals(b.gpxBytes)

    private fun sameSnapshot(a: DatabaseArchiveRows, b: DatabaseArchiveRows): Boolean =
        a.activities == b.activities && a.routes.size == b.routes.size &&
            a.references.size == b.references.size && a.routes.zip(b.routes).all { (left, right) ->
                left.copy(gpxBytes = EMPTY_PAYLOAD) == right.copy(gpxBytes = EMPTY_PAYLOAD) &&
                    left.gpxBytes.contentEquals(right.gpxBytes)
            } && a.references.zip(b.references).all { (left, right) ->
                left.copy(gpxBytes = left.gpxBytes?.let { EMPTY_PAYLOAD }) ==
                    right.copy(gpxBytes = right.gpxBytes?.let { EMPTY_PAYLOAD }) &&
                    (left.gpxBytes?.contentEquals(right.gpxBytes) ?: (right.gpxBytes == null))
            }

    private fun readDatabaseSnapshot(routesOnly: Boolean, selectedRoutes: List<PersonalRouteRow>? = null): DatabaseArchiveRows = try {
        db.runInTransaction(Callable {
            if (selectedRoutes != null) {
                val rows = selectedRoutes.map { expected ->
                    val current = db.personalRoutes().get(expected.id)
                    if (current == null || !sameRoute(current, expected)) {
                        throw PersonalArchiveExportException("ROUTE_SELECTION_CHANGED")
                    }
                    current
                }
                return@Callable DatabaseArchiveRows(emptyList(), rows, emptyList())
            }
            if (routesOnly) return@Callable DatabaseArchiveRows(emptyList(), db.personalRoutes().list(), emptyList())
            val imports = db.imports()
            val activities = imports.activities().asSequence().filter { it.state == "completed" }.map { activity ->
                if (!isCanonicalUuid(activity.id)) {
                    throw PersonalArchiveExportException("INVALID_ACTIVITY_ID", activity.id)
                }
                val asset = imports.assetOrNull(activity.assetId)
                    ?: throw PersonalArchiveExportException("ACTIVITY_ASSET_MISSING", activity.id)
                val summary = imports.summaryOrNull(activity.summaryId)
                    ?: throw PersonalArchiveExportException("ACTIVITY_SUMMARY_MISSING", activity.id)
                if (asset.id != activity.assetId || summary.assetId != activity.assetId) {
                    throw PersonalArchiveExportException("ACTIVITY_RELATION_MISMATCH", activity.id)
                }
                ActivityArchiveRows(activity, asset, summary, imports.activityPhotos(activity.id))
            }.toList()
            DatabaseArchiveRows(activities, db.personalRoutes().list(),
                activities.mapNotNull { db.personalRoutes().snapshot(it.activity.id) })
        })
    } catch (failure: PersonalArchiveExportException) {
        throw failure
    } catch (failure: Exception) {
        throw PersonalArchiveExportException("DATABASE_READ_FAILED", cause = failure)
    }

    private fun verifyAndBuildWriterInput(
        snapshot: DatabaseArchiveRows,
    ): Pair<PersonalArchiveManifest, List<ArchiveFileSnapshot>> {
        val exportedAt = clock.millis()
        val files = ArrayList<ArchiveFileSnapshot>()
        val activities = snapshot.activities.map { row ->
            val activity = row.activity
            val asset = row.asset
            if (asset.state != "ready") {
                val reason = when (asset.state) {
                    "missing" -> "TRACK_MISSING"
                    "corrupt" -> "TRACK_CORRUPT"
                    else -> "TRACK_NOT_READY"
                }
                throw PersonalArchiveExportException(reason, activity.id)
            }
            if (asset.mediaType != "application/gpx+xml" || asset.coordinateSystem != "WGS84") {
                throw PersonalArchiveExportException("UNSUPPORTED_TRACK_METADATA", activity.id)
            }
            val track = trackFiles.storedFile(asset)
                ?: throw PersonalArchiveExportException("UNSUPPORTED_TRACK_PATH", activity.id)
            verifySourceFile(track, asset.byteSize, asset.sha256, "TRACK", activity.id)
            files += ArchiveFileSnapshot(
                entryPath = "activities/${activity.id}/track.gpx",
                mimeType = asset.mediaType,
                byteSize = asset.byteSize,
                sha256 = asset.sha256,
                openStream = { openVerifiedAtUse(track, "TRACK", activity.id, null) },
            )

            row.photos.forEach { photo ->
                val photoFile = photoFiles.expectedPrivateFile(photo)
                    ?: throw PersonalArchiveExportException("UNSUPPORTED_PHOTO_PATH_OR_MIME", activity.id, photo.id)
                verifySourceFile(photoFile, photo.byteSize, photo.sha256, "PHOTO", activity.id, photo.id)
                val extension = PHOTO_EXTENSIONS[photo.mimeType]
                    ?: throw PersonalArchiveExportException("UNSUPPORTED_PHOTO_MIME", activity.id, photo.id)
                files += ArchiveFileSnapshot(
                    entryPath = "activities/${activity.id}/photos/${photo.id}.$extension",
                    mimeType = photo.mimeType,
                    byteSize = photo.byteSize,
                    sha256 = photo.sha256,
                    openStream = { openVerifiedAtUse(photoFile, "PHOTO", activity.id, photo.id) },
                    createdAtMs = photo.createdAtMs,
                    caption = photo.caption,
                    sortOrder = photo.sortOrder,
                )
            }
            ArchiveActivitySnapshot(
                activityId = activity.id,
                activityRevision = activity.revision,
                title = activity.title,
                notes = activity.notes,
                dateLocal = activity.dateLocal,
                dateSource = activity.dateSource,
                timePrecision = activity.timePrecision,
                timezoneId = activity.timezoneId,
                startedAtMs = activity.startedAtMs,
                endedAtMs = activity.endedAtMs,
                createdAtMs = activity.createdAtMs,
                updatedAtMs = activity.updatedAtMs,
                archivedAtMs = activity.archivedAtMs,
                origin = activity.origin,
                assetId = asset.id,
                assetKind = asset.kind,
                assetSourceKind = asset.sourceKind,
                coordinateSystem = asset.coordinateSystem,
                mediaType = asset.mediaType,
                originalName = asset.originalName,
                assetByteSize = asset.byteSize,
                assetSha256 = asset.sha256,
                summaryId = row.summary.id,
                summaryComputedAtMs = row.summary.computedAtMs,
                summaryPayloadJson = row.summary.payloadJson,
            )
        }
        val routes = snapshot.routes.map { route ->
            val bytes = route.gpxBytes.copyOf()
            verifyRoutePayload(bytes, route.sha256, "ROUTE", route.id)
            files += ArchiveFileSnapshot("routes/${route.id}/track.gpx", "application/gpx+xml",
                bytes.size.toLong(), route.sha256, { bytes.inputStream() })
            ArchivePersonalRoute(route.id, route.title, route.revision, route.sha256, bytes.size.toLong(),
                route.createdAtMs, route.updatedAtMs, route.sourceRouteId, route.sourceVersionId,
                route.sourceSha256, route.downloadedAtMs)
        }
        val references = snapshot.references.map { reference ->
            reference.gpxBytes?.copyOf()?.let { bytes ->
                val hash = reference.sha256 ?: throw PersonalArchiveExportException("REFERENCE_CORRUPT", reference.sessionId)
                verifyRoutePayload(bytes, hash, "REFERENCE", reference.sessionId)
                files += ArchiveFileSnapshot("references/${reference.sessionId}/track.gpx", "application/gpx+xml",
                    bytes.size.toLong(), hash, { bytes.inputStream() })
            }
            ArchiveRouteReference(reference.sessionId, reference.referenceState, reference.capturedAtMs,
                reference.routeId, reference.title, reference.localRevision, reference.sha256,
                reference.gpxBytes?.size?.toLong(), reference.sourceRouteId, reference.sourceVersionId,
                reference.sourceSha256)
        }
        return PersonalArchiveManifest(exportedAt, activities, routes, references) to files
    }

    private fun verifyRoutePayload(bytes: ByteArray, hash: String, kind: String, id: String) {
        try {
            check(bytes.isNotEmpty() && bytes.size <= PERSONAL_ROUTE_GPX_MAX_BYTES)
            check(com.example.shanji.dev.domain.track.sha256(bytes) == hash)
            GpxImporter().parse(bytes.inputStream(), CoordinateSystem.WGS84)
        } catch (failure: Exception) {
            throw PersonalArchiveExportException("${kind}_CORRUPT", id, cause = failure)
        }
    }

    private fun verifySourceFile(file: File, size: Long, sha256: String, kind: String,
        activityId: String, photoId: String? = null) {
        if (size <= 0L || !sha256.matches(Regex("[0-9a-f]{64}"))) {
            throw PersonalArchiveExportException("${kind}_CORRUPT", activityId, photoId)
        }
        if (!file.exists() || !file.isFile) {
            throw PersonalArchiveExportException("${kind}_MISSING", activityId, photoId)
        }
        val verified = try {
            when (kind) {
                "TRACK" -> trackFiles.verify(file, sha256, size)
                else -> fileMatches(file, sha256, size)
            }
        } catch (failure: FileNotFoundException) {
            throw PersonalArchiveExportException("${kind}_MISSING", activityId, photoId, failure)
        } catch (failure: IOException) {
            throw PersonalArchiveExportException("${kind}_READ_FAILED", activityId, photoId, failure)
        }
        if (!verified) throw PersonalArchiveExportException("${kind}_CORRUPT", activityId, photoId)
    }

    private fun openVerifiedAtUse(file: File, kind: String, activityId: String, photoId: String?): InputStream {
        if (!file.isFile) throw PersonalArchiveExportException("${kind}_MISSING", activityId, photoId)
        return try { FileInputStream(file) }
        catch (failure: FileNotFoundException) {
            throw PersonalArchiveExportException("${kind}_MISSING", activityId, photoId, failure)
        } catch (failure: IOException) {
            throw PersonalArchiveExportException("${kind}_READ_FAILED", activityId, photoId, failure)
        }
    }

    private fun fileMatches(file: File, expectedSha256: String, expectedSize: Long): Boolean {
        if (!file.isFile || file.length() != expectedSize) return false
        return sha256(file) == expectedSha256 && file.length() == expectedSize
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun isCanonicalUuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    private data class ActivityArchiveRows(
        val activity: ActivityRow,
        val asset: AssetRow,
        val summary: SummaryRow,
        val photos: List<ActivityPhotoRow>,
    )
}
