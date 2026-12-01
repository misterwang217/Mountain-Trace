package com.example.shanji.dev.data

import com.example.shanji.dev.domain.archive.ArchivePayloadStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/** Private, single-use payload staging for a validated archive. Never removes files it did not create. */
internal class PrivateArchivePayloadStore private constructor(
    directory: File,
    private val deleteFile: (File) -> Boolean,
) : ArchivePayloadStore {
    private val directory = directory.canonicalFile
    private val createdFiles = LinkedHashMap<String, File>()
    private val createdDirectories = LinkedHashSet<File>()
    private val rootPath = directory.canonicalFile.toPath()
    private var cleanupStarted = false
    private var discarded = false

    override fun createEntry(entryPath: String): OutputStream {
        check(!cleanupStarted) { "ARCHIVE_STAGING_CLOSED" }
        val target = resolve(entryPath)
        if (!target.parentFile!!.isDirectory) {
            val missing = ArrayList<File>()
            var parent = target.parentFile
            while (parent != null && parent.toPath().normalize().startsWith(rootPath) && !parent.exists()) {
                missing += parent
                parent = parent.parentFile
            }
            for (item in missing.asReversed()) {
                if (!item.mkdir() && !item.isDirectory) throw java.io.IOException("ARCHIVE_STAGING_UNAVAILABLE")
                createdDirectories += item
            }
        }
        if (!target.createNewFile()) throw java.io.IOException("ARCHIVE_STAGING_ENTRY_EXISTS")
        createdFiles[entryPath] = target
        return try { FileOutputStream(target) } catch (failure: Exception) {
            target.delete()
            createdFiles.remove(entryPath)
            throw failure
        }
    }

    override fun openEntry(entryPath: String): InputStream {
        check(!cleanupStarted) { "ARCHIVE_STAGING_CLOSED" }
        val file = createdFiles[entryPath] ?: throw java.io.FileNotFoundException("ARCHIVE_STAGING_ENTRY_UNKNOWN")
        if (!file.isFile || resolve(entryPath) != file) throw java.io.FileNotFoundException("ARCHIVE_STAGING_ENTRY_MISSING")
        return FileInputStream(file)
    }

    @Synchronized
    override fun discard() {
        if (discarded) return
        cleanupStarted = true
        var failure: IOException? = null
        fun deleteOwned(file: File): Boolean = try {
            if (file.exists()) {
                deleteFile(file)
                if (file.exists()) throw IOException("ARCHIVE_STAGING_CLEANUP_FAILED")
            }
            true
        } catch (cause: Exception) {
            val current = IOException("ARCHIVE_STAGING_CLEANUP_FAILED", cause)
            if (failure == null) failure = current else failure!!.addSuppressed(current)
            false
        }

        val entries = createdFiles.iterator()
        while (entries.hasNext()) {
            if (deleteOwned(entries.next().value)) entries.remove()
        }
        createdDirectories.sortedByDescending { it.toPath().nameCount }.forEach { owned ->
            if (deleteOwned(owned)) createdDirectories.remove(owned)
        }
        deleteOwned(directory)
        if (failure != null) throw failure!!
        discarded = true
    }

    private fun resolve(entryPath: String): File {
        require(entryPath.isNotBlank() && !entryPath.startsWith('/') && '\\' !in entryPath &&
            entryPath.split('/').none { it.isBlank() || it == "." || it == ".." }) { "INVALID_ENTRY_PATH" }
        val file = File(directory, entryPath)
        val canonical = file.canonicalFile.toPath()
        require(canonical.startsWith(rootPath) && canonical != rootPath) { "INVALID_ENTRY_PATH" }
        return file
    }

    companion object {
        fun create(cacheDirectory: File, deleteFile: (File) -> Boolean = { it.delete() }): PrivateArchivePayloadStore {
            if (!cacheDirectory.isDirectory && !cacheDirectory.mkdirs() && !cacheDirectory.isDirectory) {
                throw java.io.IOException("ARCHIVE_STAGING_UNAVAILABLE")
            }
            val base = File(cacheDirectory, "personal-archive-restore")
            if (!base.isDirectory && !base.mkdirs() && !base.isDirectory) {
                throw java.io.IOException("ARCHIVE_STAGING_UNAVAILABLE")
            }
            val directory = File(base, UUID.randomUUID().toString())
            if (!directory.mkdir()) throw java.io.IOException("ARCHIVE_STAGING_UNAVAILABLE")
            return PrivateArchivePayloadStore(directory, deleteFile)
        }
    }
}
