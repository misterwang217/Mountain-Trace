package com.example.shanji.dev.domain.archive

import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class PersonalArchiveManifest(
    val exportedAtEpochMillis: Long,
    val activities: List<ArchiveActivitySnapshot>,
    val routes: List<ArchivePersonalRoute> = emptyList(),
    val references: List<ArchiveRouteReference> = emptyList(),
)

data class ArchiveActivitySnapshot(
    val activityId: String,
    val activityRevision: Long,
    val title: String?,
    val notes: String?,
    val dateLocal: String,
    val dateSource: String,
    val timePrecision: String,
    val timezoneId: String?,
    val startedAtMs: Long?,
    val endedAtMs: Long?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val archivedAtMs: Long?,
    val origin: String,
    val assetId: String,
    val assetKind: String,
    val assetSourceKind: String,
    val coordinateSystem: String,
    val mediaType: String,
    val originalName: String?,
    val assetByteSize: Long,
    val assetSha256: String,
    val summaryId: String,
    val summaryComputedAtMs: Long,
    /** Preserved as its original JSON text inside a JSON string value. */
    val summaryPayloadJson: String,
)

data class ArchiveFileSnapshot(
    val entryPath: String,
    val mimeType: String,
    val byteSize: Long,
    val sha256: String,
    val openStream: () -> InputStream,
    val createdAtMs: Long? = null,
    val caption: String? = null,
    val sortOrder: Long = 0,
)

class PersonalArchiveException(val reasonCode: String, cause: Throwable? = null) : IOException(reasonCode, cause)

/** Writes v1 for legacy-only inputs, v2 when routes/references are present. Bytes are checked while streaming. */
object PersonalArchiveWriter {
    const val SCHEMA = "shanji.personal-archive"
    const val VERSION = 1
    const val VERSION_WITH_ROUTES = 2
    const val MANIFEST_ENTRY = "manifest.json"
    private const val BUFFER_SIZE = 8 * 1024
    private const val GPX_MIME = "application/gpx+xml"
    private val photoExtensions = mapOf(
        "image/jpeg" to "jpg",
        "image/png" to "png",
        "image/webp" to "webp",
    )

    internal fun validateMetadata(manifest: PersonalArchiveManifest, files: List<ArchiveFileSnapshot>) {
        validateFiles(manifest, validateActivities(manifest), files)
    }

    /** Leaves [output] open for the caller. Any exception means the resulting stream must be discarded. */
    fun write(
        output: OutputStream,
        manifest: PersonalArchiveManifest,
        files: List<ArchiveFileSnapshot>,
        limits: ArchiveReadLimits = ArchiveReadLimits.DEFAULT,
    ) {
        val activities = validateActivities(manifest)
        val plannedFiles = validateFiles(manifest, activities, files)
        val manifestBytes = serializeManifest(manifest, plannedFiles).toByteArray(Charsets.UTF_8)

        PersonalArchiveReader.validateExportManifest(manifestBytes, limits)

        ZipOutputStream(NonClosingOutputStream(output, limits.maxArchiveBytes), Charsets.UTF_8).use { zip ->
            putBytes(zip, MANIFEST_ENTRY, manifestBytes)
            plannedFiles.sortedBy { it.snapshot.entryPath }.forEach { file ->
                putVerifiedFile(zip, file.snapshot)
            }
        }
    }

    private fun validateActivities(manifest: PersonalArchiveManifest): Map<String, ArchiveActivitySnapshot> {
        if (manifest.exportedAtEpochMillis < 0) throw PersonalArchiveException("INVALID_EXPORT_TIME")
        val activities = LinkedHashMap<String, ArchiveActivitySnapshot>(manifest.activities.size)
        manifest.activities.forEach { activity ->
            if (!isCanonicalUuid(activity.activityId)) throw PersonalArchiveException("INVALID_ACTIVITY_ID")
            if (activity.activityRevision < 0 || activity.assetByteSize <= 0 || activity.summaryComputedAtMs < 0) {
                throw PersonalArchiveException("INVALID_ACTIVITY_METADATA")
            }
            if (!isCanonicalUuid(activity.assetId) || !isCanonicalUuid(activity.summaryId) ||
                activity.assetKind !in setOf("imported_original_gpx", "recorded_final_gpx")
            ) throw PersonalArchiveException("INVALID_ASSET_IDENTITY")
            if (activity.coordinateSystem != "WGS84" || activity.mediaType != GPX_MIME) {
                throw PersonalArchiveException("INVALID_ASSET_METADATA")
            }
            if (!isSha256(activity.assetSha256)) throw PersonalArchiveException("INVALID_ASSET_SHA256")
            if (activities.putIfAbsent(activity.activityId, activity) != null) {
                throw PersonalArchiveException("DUPLICATE_ACTIVITY")
            }
        }
        return activities
    }

    private fun validateFiles(
        manifest: PersonalArchiveManifest,
        activities: Map<String, ArchiveActivitySnapshot>,
        files: List<ArchiveFileSnapshot>,
    ): List<PlannedFile> {
        ArchiveRouteMetadata.validate(manifest)
        val routes = manifest.routes.associateBy { it.id }
        val references = manifest.references.associateBy { it.sessionId }
        val routeCounts = HashMap<String, Int>()
        val referenceCounts = HashMap<String, Int>()
        val seenPaths = HashSet<String>(files.size)
        val trackCounts = HashMap<String, Int>()
        val plannedFiles = ArrayList<PlannedFile>(files.size)
        for (file in files) {
            val parsed = parseEntryPath(file.entryPath)
            val activity = activities[parsed.activityId]
            if (!seenPaths.add(file.entryPath)) throw PersonalArchiveException("DUPLICATE_ENTRY")
            if (file.byteSize <= 0) throw PersonalArchiveException("INVALID_FILE_SIZE")
            if (!isSha256(file.sha256)) throw PersonalArchiveException("INVALID_FILE_SHA256")
            if (file.createdAtMs != null && file.createdAtMs < 0) throw PersonalArchiveException("INVALID_FILE_TIME")

            when (parsed.kind) {
                ArchiveFileKind.TRACK -> {
                    if (activity == null) throw PersonalArchiveException("UNKNOWN_ACTIVITY")
                    if (file.mimeType != GPX_MIME || file.createdAtMs != null || file.caption != null || file.sortOrder != 0L) {
                        throw PersonalArchiveException("INVALID_TRACK_METADATA")
                    }
                    if (file.byteSize != activity.assetByteSize || file.sha256 != activity.assetSha256) {
                        throw PersonalArchiveException("TRACK_ASSET_MISMATCH")
                    }
                    trackCounts[parsed.activityId] = (trackCounts[parsed.activityId] ?: 0) + 1
                }
                ArchiveFileKind.PHOTO -> {
                    if (activity == null) throw PersonalArchiveException("UNKNOWN_ACTIVITY")
                    val expectedExtension = photoExtensions[file.mimeType]
                        ?: throw PersonalArchiveException("UNSUPPORTED_PHOTO_MIME")
                    if (parsed.extension != expectedExtension) throw PersonalArchiveException("PHOTO_EXTENSION_MISMATCH")
                    if (file.createdAtMs == null) throw PersonalArchiveException("PHOTO_TIME_MISSING")
                    if ((file.caption?.length ?: 0) > 500 || file.sortOrder < 0) {
                        throw PersonalArchiveException("INVALID_PHOTO_METADATA")
                    }
                }
                ArchiveFileKind.ROUTE, ArchiveFileKind.REFERENCE -> {
                    if (file.mimeType != GPX_MIME || file.createdAtMs != null || file.caption != null || file.sortOrder != 0L ||
                        file.byteSize > ArchiveRouteMetadata.MAX_GPX_BYTES
                    ) throw PersonalArchiveException("INVALID_ROUTE_FILE_METADATA")
                    val metadata = if (parsed.kind == ArchiveFileKind.ROUTE) {
                        val route = routes[parsed.activityId] ?: throw PersonalArchiveException("UNKNOWN_ROUTE")
                        routeCounts[parsed.activityId] = (routeCounts[parsed.activityId] ?: 0) + 1
                        route.byteSize to route.sha256
                    } else {
                        val reference = references[parsed.activityId] ?: throw PersonalArchiveException("UNKNOWN_REFERENCE")
                        if (reference.referenceState != "referenced") throw PersonalArchiveException("INVALID_EMPTY_REFERENCE")
                        referenceCounts[parsed.activityId] = (referenceCounts[parsed.activityId] ?: 0) + 1
                        reference.byteSize to reference.sha256
                    }
                    if (file.byteSize != metadata.first || file.sha256 != metadata.second) {
                        throw PersonalArchiveException("ROUTE_FILE_MISMATCH")
                    }
                }
            }
            val fileId = if (parsed.kind == ArchiveFileKind.TRACK) checkNotNull(activity).assetId else parsed.fileId
            plannedFiles += PlannedFile(file, parsed.activityId, parsed.kind, fileId)
        }
        activities.keys.forEach { activityId ->
            if (trackCounts[activityId] != 1) throw PersonalArchiveException("ACTIVITY_TRACK_COUNT")
        }
        routes.keys.forEach { if (routeCounts[it] != 1) throw PersonalArchiveException("ROUTE_FILE_COUNT") }
        references.values.forEach {
            if (it.referenceState == "referenced" && referenceCounts[it.sessionId] != 1) {
                throw PersonalArchiveException("REFERENCE_FILE_COUNT")
            }
        }
        return plannedFiles
    }

    private fun parseEntryPath(path: String): ParsedEntryPath {
        if (path.isBlank() || path.startsWith('/') || path.startsWith('\\') || '\\' in path ||
            path.any { it.code < 0x20 } || path.split('/').any { it.isEmpty() || it == "." || it == ".." }
        ) throw PersonalArchiveException("INVALID_ENTRY_PATH")

        val parts = path.split('/')
        if (parts.size == 3 && parts[0] in setOf("routes", "references") && parts[2] == "track.gpx" && isCanonicalUuid(parts[1])) {
            return ParsedEntryPath(parts[1], if (parts[0] == "routes") ArchiveFileKind.ROUTE else ArchiveFileKind.REFERENCE, parts[1], null)
        }
        if (parts.size == 3 && parts[0] == "activities" && parts[2] == "track.gpx" && isCanonicalUuid(parts[1])) {
            return ParsedEntryPath(parts[1], ArchiveFileKind.TRACK, parts[1], null)
        }
        if (parts.size == 4 && parts[0] == "activities" && parts[2] == "photos" && isCanonicalUuid(parts[1])) {
            val filename = parts[3]
            val dot = filename.lastIndexOf('.')
            if (dot <= 0 || !isCanonicalUuid(filename.substring(0, dot))) {
                throw PersonalArchiveException("INVALID_ENTRY_PATH")
            }
            val extension = filename.substring(dot + 1)
            if (extension !in photoExtensions.values) throw PersonalArchiveException("INVALID_ENTRY_PATH")
            return ParsedEntryPath(parts[1], ArchiveFileKind.PHOTO, filename.substring(0, dot), extension)
        }
        throw PersonalArchiveException("INVALID_ENTRY_PATH")
    }

    private fun serializeManifest(
        manifest: PersonalArchiveManifest,
        files: List<PlannedFile>,
    ): String = buildString {
        append("{\"schema\":")
        appendJsonString(SCHEMA)
        val version = if (manifest.routes.isEmpty() && manifest.references.isEmpty()) VERSION else VERSION_WITH_ROUTES
        append(",\"version\":$version,\"exportedAtEpochMillis\":${manifest.exportedAtEpochMillis},\"activities\":[")
        manifest.activities.sortedBy { it.activityId }.forEachIndexed { index, activity ->
            if (index > 0) append(',')
            appendActivity(activity)
        }
        if (version == VERSION_WITH_ROUTES) {
            append("],\"routes\":[")
            manifest.routes.sortedBy { it.id }.forEachIndexed { index, route ->
                if (index > 0) append(',')
                appendRoute(route)
            }
            append("],\"references\":[")
            manifest.references.sortedBy { it.sessionId }.forEachIndexed { index, reference ->
                if (index > 0) append(',')
                appendReference(reference)
            }
        }
        append("],\"files\":[")
        files.sortedBy { it.snapshot.entryPath }.forEachIndexed { index, planned ->
            if (index > 0) append(',')
            appendFile(planned)
        }
        append("]}")
    }

    private fun StringBuilder.appendActivity(activity: ArchiveActivitySnapshot) {
        append('{')
        appendJsonField("activityId", activity.activityId)
        appendJsonField("activityRevision", activity.activityRevision)
        appendJsonField("title", activity.title)
        appendJsonField("notes", activity.notes)
        appendJsonField("dateLocal", activity.dateLocal)
        appendJsonField("dateSource", activity.dateSource)
        appendJsonField("timePrecision", activity.timePrecision)
        appendJsonField("timezoneId", activity.timezoneId)
        appendJsonField("startedAtMs", activity.startedAtMs)
        appendJsonField("endedAtMs", activity.endedAtMs)
        appendJsonField("createdAtMs", activity.createdAtMs)
        appendJsonField("updatedAtMs", activity.updatedAtMs)
        appendJsonField("archivedAtMs", activity.archivedAtMs)
        appendJsonField("origin", activity.origin)
        appendJsonField("assetId", activity.assetId)
        appendJsonField("assetKind", activity.assetKind)
        appendJsonField("assetSourceKind", activity.assetSourceKind)
        appendJsonField("coordinateSystem", activity.coordinateSystem)
        appendJsonField("mediaType", activity.mediaType)
        appendJsonField("originalName", activity.originalName)
        appendJsonField("assetByteSize", activity.assetByteSize)
        appendJsonField("assetSha256", activity.assetSha256)
        appendJsonField("summaryId", activity.summaryId)
        appendJsonField("summaryComputedAtMs", activity.summaryComputedAtMs)
        appendJsonField("summaryPayloadJson", activity.summaryPayloadJson, last = true)
        append('}')
    }

    private fun StringBuilder.appendRoute(route: ArchivePersonalRoute) {
        append('{')
        appendJsonField("id", route.id)
        appendJsonField("title", route.title)
        appendJsonField("revision", route.revision)
        appendJsonField("sha256", route.sha256)
        appendJsonField("byteSize", route.byteSize)
        appendJsonField("createdAtMs", route.createdAtMs)
        appendJsonField("updatedAtMs", route.updatedAtMs)
        appendJsonField("sourceRouteId", route.sourceRouteId)
        appendJsonField("sourceVersionId", route.sourceVersionId)
        appendJsonField("sourceSha256", route.sourceSha256)
        appendJsonField("downloadedAtMs", route.downloadedAtMs, last = true)
        append('}')
    }

    private fun StringBuilder.appendReference(reference: ArchiveRouteReference) {
        append('{')
        appendJsonField("sessionId", reference.sessionId)
        appendJsonField("referenceState", reference.referenceState)
        appendJsonField("capturedAtMs", reference.capturedAtMs)
        appendJsonField("routeId", reference.routeId)
        appendJsonField("title", reference.title)
        appendJsonField("localRevision", reference.localRevision)
        appendJsonField("sha256", reference.sha256)
        appendJsonField("byteSize", reference.byteSize)
        appendJsonField("sourceRouteId", reference.sourceRouteId)
        appendJsonField("sourceVersionId", reference.sourceVersionId)
        appendJsonField("sourceSha256", reference.sourceSha256, last = true)
        append('}')
    }

    private fun StringBuilder.appendFile(file: PlannedFile) {
        append('{')
        appendJsonField("activityId", file.activityId)
        appendJsonField("kind", file.kind.wireName)
        appendJsonField("id", file.fileId)
        appendJsonField("entryPath", file.snapshot.entryPath)
        appendJsonField("mimeType", file.snapshot.mimeType)
        appendJsonField("byteSize", file.snapshot.byteSize)
        appendJsonField("sha256", file.snapshot.sha256)
        val extendedPhoto = file.kind == ArchiveFileKind.PHOTO &&
            (file.snapshot.caption != null || file.snapshot.sortOrder != 0L)
        appendJsonField("createdAtMs", file.snapshot.createdAtMs, last = !extendedPhoto)
        if (extendedPhoto) {
            appendJsonField("caption", file.snapshot.caption)
            appendJsonField("sortOrder", file.snapshot.sortOrder, last = true)
        }
        append('}')
    }

    private fun StringBuilder.appendJsonField(name: String, value: String?, last: Boolean = false) {
        appendJsonString(name)
        append(':')
        if (value == null) append("null") else appendJsonString(value)
        if (!last) append(',')
    }

    private fun StringBuilder.appendJsonField(name: String, value: Long?, last: Boolean = false) {
        appendJsonString(name)
        append(':')
        if (value == null) append("null") else append(value)
        if (!last) append(',')
    }

    private fun StringBuilder.appendJsonField(name: String, value: Long, last: Boolean = false) =
        appendJsonField(name, value as Long?, last)

    private fun StringBuilder.appendJsonString(value: String) {
        append('"')
        value.forEach { character ->
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20 || character in '\uD800'..'\uDFFF') {
                    append("\\u").append(character.code.toString(16).padStart(4, '0'))
                } else {
                    append(character)
                }
            }
        }
        append('"')
    }

    private fun putBytes(zip: ZipOutputStream, path: String, bytes: ByteArray) {
        zip.putNextEntry(stableZipEntry(path))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun putVerifiedFile(zip: ZipOutputStream, file: ArchiveFileSnapshot) {
        val digest = MessageDigest.getInstance("SHA-256")
        var byteCount = 0L
        zip.putNextEntry(stableZipEntry(file.entryPath))
        file.openStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (count.toLong() > file.byteSize - byteCount) throw PersonalArchiveException("FILE_SIZE_MISMATCH")
                byteCount += count
                digest.update(buffer, 0, count)
                zip.write(buffer, 0, count)
            }
        }
        if (byteCount != file.byteSize) throw PersonalArchiveException("FILE_SIZE_MISMATCH")
        val actualSha256 = digest.digest().toLowerHex()
        if (actualSha256 != file.sha256) throw PersonalArchiveException("FILE_SHA256_MISMATCH")
        zip.closeEntry()
    }

    private fun stableZipEntry(path: String) = ZipEntry(path).apply { time = 0L }

    private class NonClosingOutputStream(output: OutputStream, private val limit: Long) : FilterOutputStream(output) {
        private var written = 0L
        override fun write(value: Int) {
            if (written == limit) throw PersonalArchiveException("ARCHIVE_SIZE_LIMIT")
            out.write(value)
            written++
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length.toLong() > limit - written) throw PersonalArchiveException("ARCHIVE_SIZE_LIMIT")
            out.write(bytes, offset, length)
            written += length.toLong()
        }
        override fun close() = flush()
    }

    private fun isCanonicalUuid(value: String): Boolean =
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    private fun isSha256(value: String): Boolean = value.matches(Regex("[0-9a-f]{64}"))

    private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private enum class ArchiveFileKind(val wireName: String) { TRACK("track"), PHOTO("photo"), ROUTE("route"), REFERENCE("reference") }

    private data class ParsedEntryPath(
        val activityId: String,
        val kind: ArchiveFileKind,
        val fileId: String,
        val extension: String?,
    )

    private data class PlannedFile(
        val snapshot: ArchiveFileSnapshot,
        val activityId: String,
        val kind: ArchiveFileKind,
        val fileId: String,
    )
}
