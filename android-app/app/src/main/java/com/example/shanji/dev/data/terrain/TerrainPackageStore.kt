package com.example.shanji.dev.data.terrain

import android.content.Context
import android.util.AtomicFile
import com.example.shanji.dev.domain.track.RouteElevationAnalysis
import com.amap.api.maps.model.LatLng
import com.example.shanji.dev.ui.map.terrain.LocalTerrainTileProvider
import com.example.shanji.dev.ui.map.terrain.TerrainPackageCatalog
import com.example.shanji.dev.ui.map.terrain.TerrainPackageDescriptor
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.zip.ZipInputStream

internal data class SelectedTerrainPackage(val descriptor: TerrainPackageDescriptor,
    val reader: LocalTerrainTileProvider.PayloadReader, val isImported: Boolean)

internal data class TerrainPackageEntry(val version: String, val name: String,
    val bytes: Long, val active: Boolean, val metadataValid: Boolean)

internal data class TerrainRouteOption(val version: String?,val name: String,
    val coverage: TerrainRouteCoverage,val active: Boolean)

internal data class TerrainBatchImportResult(val processed: Int,val added: Int)

/** Immutable resource versions, separate from activity/GPX/photo/archive storage. No network. */
internal class TerrainPackageStore(context: Context) {
    private val context = context.applicationContext
    private val root = File(this.context.noBackupFilesDir.canonicalFile,"terrain_packages")
    private val selection = AtomicFile(File(root,"active.json"))

    fun selected(): SelectedTerrainPackage = selectedSources().single()

    fun selectedSources(): List<SelectedTerrainPackage> = synchronized(lock) {
        if (!selection.baseFile.exists() && !File(root,"active.json.bak").exists()) return@synchronized listOf(bundled())
        val active = JSONObject(String(selection.readFully(),Charsets.UTF_8))
        when (active.getString("kind")) {
            "builtin" -> listOf(bundled())
            "local" -> {
                val folder = active.getString("folder")
                require(versionPattern.matches(folder)) { "invalid_terrain_selection" }
                val directory = File(root,folder)
                require(directory.canonicalFile.parentFile == root.canonicalFile) { "invalid_terrain_path" }
                val source = inspect(directory)
                require(versionName(source.descriptor) == folder) { "terrain_version_mismatch" }
                listOf(source)
            }
            "group" -> {
                val folders = active.getJSONArray("folders")
                require(folders.length() in 2..8) { "invalid_terrain_group" }
                val versions = (0 until folders.length()).map { folders.getString(it) }
                require(versions.distinct().size == versions.size) { "invalid_terrain_group" }
                versions.map(::inspectVersion).also(::checkGroupBudget)
            }
            else -> throw IOException("unsupported_terrain_selection")
        }
    }

    fun useBuiltin() = synchronized(lock) { prepareRoot(); writeSelection(JSONObject().put("kind","builtin")) }

    fun useTogether(versions: List<String>,cancelled: () -> Boolean = { false }): Int = synchronized(lock) {
        require(versions.size in 2..8 && versions.distinct().size == versions.size) { "invalid_terrain_group" }
        val sources = versions.map(::inspectVersion)
        checkGroupBudget(sources)
        sources.forEach { checkCancelled(cancelled); validatePayload(it,cancelled) }
        checkCancelled(cancelled)
        writeSelection(JSONObject().put("kind","group").put("folders",JSONArray(versions)))
        versions.size
    }

    private fun checkGroupBudget(sources: List<SelectedTerrainPackage>) {
        // Bounds decoded bitmap and path count only, not a guarantee of total process RAM/performance.
        require(sources.sumOf { it.descriptor.width.toLong() * it.descriptor.height } <= 4L * 1024 * 1024 &&
            sources.sumOf { it.descriptor.contourPaths } <= 8000) { "terrain_group_budget" }
    }

    fun routeOptions(route: RouteElevationAnalysis,cancelled: () -> Boolean = { false }): List<TerrainRouteOption> = synchronized(lock) {
        val active = activeVersions()
        val builtin = bundled()
        val result = mutableListOf(TerrainRouteOption(null,builtin.descriptor.name,
            TerrainRouteCoverage.classify(builtin.descriptor,route,cancelled),active.isEmpty()))
        packages().filter { it.metadataValid }.forEach { entry ->
            checkCancelled(cancelled)
            val source = inspectVersion(entry.version)
            result += TerrainRouteOption(entry.version,source.descriptor.name,
                TerrainRouteCoverage.classify(source.descriptor,route,cancelled),entry.active)
        }
        result
    }

    /** Metadata bounds only; not proof of altitude validity or actual rendered coverage. */
    fun selectedRouteCoverage(route: RouteElevationAnalysis,cancelled: () -> Boolean = { false }): TerrainRouteCoverage = synchronized(lock) {
        TerrainRouteCoverage.classify(selectedSources().map { it.descriptor },route,cancelled)
    }

    /** Explicit route-match action. Keep a fully covering current group after validating every member. */
    fun useForRoute(route: RouteElevationAnalysis,cancelled: () -> Boolean = { false }): String? = synchronized(lock) {
        val current = selectedSources()
        if (current.size > 1 && TerrainRouteCoverage.classify(current.map { it.descriptor },route,cancelled) == TerrainRouteCoverage.FULL) {
            current.forEach { checkCancelled(cancelled); validatePayload(it,cancelled) }
            checkCancelled(cancelled)
            return@synchronized current.joinToString("、") { it.descriptor.name }
        }
        val options = routeOptions(route,cancelled).filter { it.coverage == TerrainRouteCoverage.FULL }
        val choice = options.firstOrNull { it.active } ?: options.firstOrNull() ?: return@synchronized null
        val source = choice.version?.let(::inspectVersion) ?: bundled()
        validatePayload(source,cancelled)
        checkCancelled(cancelled)
        if (!choice.active || activeVersions().size > 1) {
            if (choice.version == null) useBuiltin() else writeSelection(JSONObject().put("kind","local").put("folder",choice.version))
        }
        choice.name
    }

    /** Metadata inspection only; switching performs full payload validation. Invalid versions stay visible. */
    fun packages(): List<TerrainPackageEntry> = synchronized(lock) {
        val active = activeVersions()
        if (!root.exists()) return@synchronized emptyList()
        val directories = root.listFiles() ?: throw IOException("terrain_directory_unavailable")
        directories.filter { versionPattern.matches(it.name) }.sortedBy { it.name }.map { directory ->
            val source = try { inspectVersion(directory.name) } catch (_: Exception) { null }
            TerrainPackageEntry(directory.name,source?.descriptor?.name ?: "地形包说明损坏（${directory.name.take(20)}…）",
                if (source != null) limits.keys.sumOf { File(directory,it).length() } else 0L,
                directory.name in active,source != null)
        }
    }

    fun useImported(version: String,cancelled: () -> Boolean = { false }): String = synchronized(lock) {
        val source = inspectVersion(version)
        validatePayload(source,cancelled)
        checkCancelled(cancelled)
        writeSelection(JSONObject().put("kind","local").put("folder",version))
        source.descriptor.name
    }

    /** Only inactive owned resource leaves may be deleted. Preflight everything before deleting anything. */
    fun deleteImported(version: String) = synchronized(lock) {
        require(version !in activeVersions()) { "terrain_package_active" }
        val directory = versionDirectory(version)
        require(directory.isDirectory) { "terrain_package_missing" }
        val children = directory.listFiles() ?: throw IOException("terrain_directory_unavailable")
        require(children.all { it.name in limits && it.isFile && it.canonicalFile == it.absoluteFile }) {
            "unexpected_terrain_files"
        }
        children.forEach { if (!it.delete()) throw IOException("terrain_delete_incomplete") }
        if (!directory.delete()) throw IOException("terrain_delete_incomplete")
    }

    private fun activeVersions(): Set<String> {
        // A damaged pointer blocks deletion until the user explicitly selects a known source.
        return selectedSources().filter { it.isImported }.map { versionName(it.descriptor) }.toSet()
    }
    private fun versionDirectory(version: String): File {
        require(versionPattern.matches(version)) { "invalid_terrain_selection" }
        val directory = File(root,version)
        require(directory.canonicalFile.parentFile == root.canonicalFile && directory.canonicalFile == directory.absoluteFile) {
            "invalid_terrain_path"
        }
        return directory
    }
    private fun inspectVersion(version: String): SelectedTerrainPackage {
        val source = inspect(versionDirectory(version))
        require(versionName(source.descriptor) == version) { "terrain_version_mismatch" }
        return source
    }

    /** Sequential bounded import. Never changes selection; normal failure rolls back only new owned versions. */
    fun importPackages(openers: List<() -> InputStream>,cancelled: () -> Boolean = { false }): TerrainBatchImportResult = synchronized(lock) {
        require(openers.size in 1..8) { "terrain_batch_count" }
        selectedSources() // Corrupt selection must be explicitly recovered, not overwritten or hidden.
        prepareRoot()
        val before = versionDirectories()
        try {
            openers.forEach { open ->
                checkCancelled(cancelled)
                open().use { importOne(it,false,cancelled) }
            }
            checkCancelled(cancelled)
            TerrainBatchImportResult(openers.size,(versionDirectories() - before).size)
        } catch (error: Exception) {
            try {
                (versionDirectories() - before).forEach { version ->
                    try { deleteImported(version) } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
                }
            } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    private fun versionDirectories(): Set<String> = (root.listFiles() ?: throw IOException("terrain_directory_unavailable"))
        .filter { it.isDirectory && versionPattern.matches(it.name) }.map { it.name }.toSet()

    /** Copies only the four fixed portable-package members; never extracts archive paths. */
    fun importPackage(input: InputStream,cancelled: () -> Boolean = { false }): String = importOne(input,true,cancelled)

    private fun importOne(input: InputStream,select: Boolean,cancelled: () -> Boolean): String = synchronized(lock) {
        prepareRoot()
        root.listFiles().orEmpty().filter { it.isDirectory && stagingPattern.matches(it.name) }.forEach(::cleanStaging)
        val staging = File(root,".import-${UUID.randomUUID()}")
        require(staging.canonicalFile.parentFile == root.canonicalFile && staging.mkdir()) { "cannot_stage_terrain" }
        try {
            val names = mutableSetOf<String>()
            ZipInputStream(LimitedInput(input,40L * 1024 * 1024,cancelled)).use { zip ->
                while (true) {
                    checkCancelled(cancelled)
                    val entry = zip.nextEntry ?: break
                    val limit = limits[entry.name] ?: throw IOException("unexpected_terrain_member")
                    require(!entry.isDirectory && names.add(entry.name) && entry.size <= limit) { "invalid_terrain_member" }
                    FileOutputStream(File(staging,entry.name)).use { output ->
                        val buffer = ByteArray(8192); var size = 0
                        while (true) {
                            checkCancelled(cancelled)
                            val count = zip.read(buffer)
                            if (count < 0) break
                            size += count
                            require(size <= limit) { "terrain_member_too_large" }
                            output.write(buffer,0,count)
                        }
                        output.fd.sync()
                    }
                    zip.closeEntry() // ZipInputStream verifies each entry CRC while finishing it.
                }
            }
            require(names == limits.keys) { "terrain_members_missing" }
            val source = inspect(staging)
            validatePayload(source,cancelled)
            checkCancelled(cancelled)
            val destination = File(root,versionName(source.descriptor))
            if (destination.exists()) {
                // Reimport is idempotent; do not overwrite an existing immutable version.
                val existing = inspect(destination)
                require(existing.descriptor.manifestSha256 == source.descriptor.manifestSha256 && existing.descriptor.id == source.descriptor.id)
                validatePayload(existing,cancelled)
            } else {
                val versions = root.listFiles().orEmpty().count { it.isDirectory && versionPattern.matches(it.name) }
                require(versions < 8) { "terrain_version_limit" }
                require(destination.canonicalFile.parentFile == root.canonicalFile && staging.renameTo(destination)) { "terrain_commit_failed" }
            }
            checkCancelled(cancelled)
            if (select) writeSelection(JSONObject().put("kind","local").put("folder",destination.name))
            source.descriptor.name
        } finally {
            // This owned staging directory can only contain the four known leaves. No recursive deletion.
            cleanStaging(staging)
        }
    }

    private fun bundled(): SelectedTerrainPackage {
        val descriptor = TerrainPackageCatalog.loadDefault(context)
        return SelectedTerrainPackage(descriptor, { name,limit ->
            require(name in limits) { "unexpected_terrain_payload" }
            TerrainPackageCatalog.readAsset(context,"${descriptor.directory}/$name",limit)
        },false)
    }
    private fun inspect(directory: File): SelectedTerrainPackage {
        val index = JSONObject(String(readFile(directory,"package.json",65536),Charsets.UTF_8))
        require(index.getString("format") == "shanji-terrain" && index.get("version") == 1) { "unsupported_terrain_package" }
        val bytes = readFile(directory,"manifest.json",65536)
        require(TerrainPackageDescriptor.sha256(bytes) == index.getString("manifestSha256")) { "terrain_manifest_hash_mismatch" }
        val descriptor = TerrainPackageDescriptor.parse("local-package",bytes)
        require(descriptor.id == index.getString("packageId")) { "terrain_package_id_mismatch" }
        return SelectedTerrainPackage(descriptor,{ name,limit -> readFile(directory,name,limit) },true)
    }
    private fun validatePayload(source: SelectedTerrainPackage,cancelled: () -> Boolean) {
        // Identity projection checks the shared parser/renderer structure only, never field accuracy.
        LocalTerrainTileProvider(source.descriptor,{ lon,lat -> LatLng(lat,lon) },{ cancelled() },source.reader).close()
    }
    private fun cleanStaging(directory: File) {
        require(directory.canonicalFile.parentFile == root.canonicalFile && stagingPattern.matches(directory.name))
        limits.keys.forEach { File(directory,it).delete() }
        directory.delete()
    }
    private fun readFile(directory: File,name: String,limit: Int): ByteArray {
        require(name in limits && directory.canonicalFile.parentFile == root.canonicalFile) { "invalid_terrain_payload_path" }
        val file = File(directory,name)
        require(file.isFile && file.canonicalFile.parentFile == directory.canonicalFile && file.length() <= limit) { "invalid_terrain_payload" }
        FileInputStream(file).use { input ->
            val result = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer); if (count < 0) return result.toByteArray()
                require(result.size() + count <= limit) { "terrain_payload_too_large" }
                result.write(buffer,0,count)
            }
        }
    }
    private fun prepareRoot() { require(root.isDirectory || root.mkdirs()) { "terrain_directory_unavailable" } }
    private fun writeSelection(value: JSONObject) {
        val output = selection.startWrite()
        try { output.write(value.toString().toByteArray(Charsets.UTF_8)); selection.finishWrite(output) }
        catch (error: Exception) { selection.failWrite(output); throw error }
    }
    private fun versionName(descriptor: TerrainPackageDescriptor) = "${descriptor.id}-${descriptor.manifestSha256}"

    private class LimitedInput(private val input: InputStream,private val maximum: Long,
        private val cancelled: () -> Boolean) : InputStream() {
        private var count = 0L
        override fun read(): Int {
            checkCancelled(cancelled); val value = input.read()
            if (value >= 0) { count++; require(count <= maximum) { "terrain_archive_too_large" } }
            return value
        }
        override fun read(buffer: ByteArray,offset: Int,length: Int): Int {
            checkCancelled(cancelled); val size = input.read(buffer,offset,length)
            if (size > 0) { count += size; require(count <= maximum) { "terrain_archive_too_large" } }
            return size
        }
        override fun close() = input.close()
    }
    private companion object {
        val lock = Any()
        val versionPattern = Regex("[a-z0-9][a-z0-9-]{0,63}-[a-f0-9]{64}")
        val stagingPattern = Regex("\\.import-[a-f0-9-]{36}")
        val limits = mapOf("manifest.json" to 65536,"package.json" to 65536,
            "hillshade.png" to 16 * 1024 * 1024,"contours-wgs84.geojson" to 16 * 1024 * 1024)
        fun checkCancelled(cancelled: () -> Boolean) {
            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("terrain_import_cancelled")
        }
    }
}
