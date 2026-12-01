package com.example.shanji.dev.data.terrain

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import org.json.JSONObject

/** Explicit foreground operation. Completed cache files may be reused; partial downloads never are. */
internal class TerrainRegionDownloader(private val root: File,
    private val fetch: (TerrainDownloadPackage, (InputStream) -> Unit) -> Unit = ::httpsTerrainFile) {
    fun download(region: TerrainDownloadRegion, cancelled: () -> Boolean = { false },
                 progress: (Int, Int) -> Unit = { _, _ -> }): List<File> = synchronized(lock) {
        fun check() { if (cancelled()) throw CancellationException() }
        require(region.packages.size in 1..8 && region.bytes <= 128L * 1024 * 1024) { "download_budget" }
        require(root.canonicalFile == root.absoluteFile && (root.isDirectory || root.mkdirs())) { "download_cache_path" }
        region.packages.mapIndexed { index, item ->
            check(); TerrainDownloadCatalog.url(item.url)
            require(item.bytes in 1..32L * 1024 * 1024 && item.sha256.matches(Regex("[a-f0-9]{64}"))) { "download_identity" }
            val target = File(root, item.sha256 + ".zip")
            require(target.canonicalFile == target.absoluteFile) { "download_cache_path" }
            if (target.exists()) {
                require(valid(target, item, cancelled)) { "download_cache_corrupt" }
            } else {
                val part = File(root, "." + UUID.randomUUID().toString() + ".part")
                try {
                    part.outputStream().use { output ->
                        fetch(item) { input ->
                            val buffer = ByteArray(64 * 1024); var received = 0L
                            val started = System.nanoTime()
                            while (true) {
                                check(); require(System.nanoTime() - started <= 120_000_000_000L) { "download_timeout" }
                                val size = input.read(buffer); if (size < 0) break
                                received += size; require(received <= item.bytes) { "download_size" }; output.write(buffer, 0, size)
                            }
                            require(received == item.bytes) { "download_truncated" }
                        }
                    }
                    check(); require(valid(part, item, cancelled)) { "download_hash" }
                    require(!target.exists() && part.renameTo(target)) { "download_publish" }
                } finally { if (part.exists()) kotlin.check(part.delete()) { "download_cleanup" } }
            }
            check(); progress(index + 1, region.packages.size); target
        }
    }
    fun verifyIdentity(file: File, item: TerrainDownloadPackage) {
        ZipFile(file).use { zip ->
            val entry = requireNotNull(zip.getEntry("package.json")) { "download_package_identity" }
            val json = zip.getInputStream(entry).use { JSONObject(String(TerrainDownloadCatalog.read(it, 65536), Charsets.UTF_8)) }
            require(json.getString("packageId") == item.packageId) { "download_package_identity" }
        }
    }
    private fun valid(file: File, item: TerrainDownloadPackage, cancelled: () -> Boolean): Boolean {
        if (!file.isFile || file.length() != item.bytes) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (cancelled()) throw CancellationException()
                val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == item.sha256
    }
    companion object { private val lock = Any() }
}

private fun httpsTerrainFile(item: TerrainDownloadPackage, consume: (InputStream) -> Unit) {
    val connection = TerrainDownloadCatalog.url(item.url).toURL().openConnection() as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 15_000; connection.readTimeout = 15_000
        connection.setRequestProperty("Accept-Encoding", "identity")
        require(connection.responseCode == 200 && (connection.contentLengthLong == -1L || connection.contentLengthLong == item.bytes)) { "download_http" }
        connection.inputStream.use(consume)
    } finally { connection.disconnect() }
}
