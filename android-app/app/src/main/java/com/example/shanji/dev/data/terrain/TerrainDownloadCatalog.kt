package com.example.shanji.dev.data.terrain

import org.json.JSONObject
import java.net.URI
import java.io.InputStream
import java.io.ByteArrayOutputStream

internal data class TerrainDownloadPackage(val url: String, val bytes: Long, val sha256: String, val packageId: String)
internal data class TerrainDownloadRegion(val id: String, val name: String, val bounds: List<Double>, val packages: List<TerrainDownloadPackage>) {
    val bytes: Long get() = packages.sumOf { it.bytes }
}

/** User-selected catalog is a pinned download instruction, never an executable or a tracking upload. */
internal object TerrainDownloadCatalog {
    const val MAX_BYTES = 256 * 1024
    fun read(input: InputStream, limit: Int = MAX_BYTES): ByteArray {
        val output = ByteArrayOutputStream(); val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer); if (n < 0) break
            require(output.size() + n <= limit) { "catalog_size" }; output.write(buffer, 0, n)
        }
        return output.toByteArray()
    }
    fun url(value: String): URI {
        val uri = URI(value)
        require(value.length <= 2048 && uri.scheme == "https" && !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawPath.matches(Regex("/[A-Za-z0-9/_.-]+")) && ".." !in uri.path.split('/')) { "invalid_download_url" }
        return uri
    }
    fun parse(bytes: ByteArray): List<TerrainDownloadRegion> {
        require(bytes.size in 1..MAX_BYTES) { "catalog_size" }
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        require(json.getString("format") == "shanji-terrain-download-catalog" && json.get("version") == 1) { "catalog_format" }
        val rows = json.getJSONArray("regions")
        require(rows.length() in 1..64) { "catalog_regions" }
        val ids = mutableSetOf<String>()
        var origin: Triple<String, String, Int>? = null
        return (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            val id = row.getString("id"); val name = row.getString("name")
            require(id.matches(Regex("[a-z0-9][a-z0-9-]{0,59}")) && ids.add(id) && name.isNotBlank() && name.length <= 70) { "catalog_identity" }
            val box = row.getJSONArray("bounds")
            require(box.length() == 4) { "catalog_bounds" }
            val b = (0..3).map { box.getDouble(it) }
            require(b.all { it.isFinite() } && b[0] >= -180 && b[0] < b[2] && b[2] <= 180 && b[2] - b[0] < 180 &&
                b[1] > -85 && b[1] < b[3] && b[3] < 85) { "catalog_bounds" }
            val files = row.getJSONArray("packages")
            require(files.length() in 1..8) { "catalog_packages" }
            val hashes = mutableSetOf<String>(); val packageIds = mutableSetOf<String>()
            val packages = (0 until files.length()).map { n ->
                val file = files.getJSONObject(n)
                val location = file.getString("url"); val uri = url(location)
                val current = Triple(uri.scheme, uri.host.lowercase(), uri.port.takeIf { it >= 0 } ?: 443)
                if (origin == null) origin = current
                require(origin == current) { "catalog_mixed_hosts" }
                val size = file.get("bytes")
                require(size is Int || size is Long) { "catalog_package_size" }
                val count = (size as Number).toLong()
                val hash = file.getString("sha256"); val packageId = file.getString("packageId")
                require(count in 1..(32L * 1024 * 1024) && hash.matches(Regex("[a-f0-9]{64}")) && hashes.add(hash) &&
                    packageId.matches(Regex("[a-z0-9][a-z0-9-]{0,63}")) && packageIds.add(packageId)) { "catalog_package_identity" }
                TerrainDownloadPackage(location, count, hash, packageId)
            }
            require(packages.sumOf { it.bytes } <= 128L * 1024 * 1024) { "catalog_region_size" }
            TerrainDownloadRegion(id, name, b, packages)
        }
    }
}
