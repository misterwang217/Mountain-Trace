package com.example.shanji.dev.data

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivateArchivePayloadStoreTest {
    // A relative path needs a fixture on the same drive as the test working directory.
    @get:Rule val temp = TemporaryFolder(File(".").absoluteFile)

    @Test fun failedDeleteCanRetry() {
        val cache = temp.newFolder("cache")
        var blocked = true
        val store = PrivateArchivePayloadStore.create(cache) { file ->
            if (blocked && file.name == "photo.jpg") false else file.delete()
        }
        val trackPath = "activities/a/track.gpx"
        val photoPath = "activities/a/photos/photo.jpg"
        store.createEntry(trackPath).use { it.write(1) }
        val photoBytes = byteArrayOf(2, 3, 4)
        store.createEntry(photoPath).use { it.write(photoBytes) }
        val staging = File(cache, "personal-archive-restore").listFiles()!!.single()

        assertThrows(IOException::class.java) { store.discard() }
        assertArrayEquals(photoBytes, File(staging, photoPath).readBytes())
        assertFalse(File(staging, trackPath).exists())
        assertThrows(IllegalStateException::class.java) { store.openEntry(photoPath) }
        assertThrows(IllegalStateException::class.java) { store.createEntry("new.gpx") }

        blocked = false
        store.discard()
        store.discard()
        assertFalse(staging.exists())
    }

    @Test fun foreignFileBlocksCleanup() {
        val cache = temp.newFolder("cache")
        val store = PrivateArchivePayloadStore.create(cache)
        store.createEntry("activities/a/track.gpx").use { it.write(1) }
        val staging = File(cache, "personal-archive-restore").listFiles()!!.single()
        val foreign = File(staging, "foreign.txt").also { it.writeText("keep") }

        assertThrows(IOException::class.java) { store.discard() }
        assertEquals("keep", foreign.readText())
        assertFalse(File(staging, "activities/a/track.gpx").exists())
        assertThrows(IllegalStateException::class.java) { store.openEntry("activities/a/track.gpx") }
        assertTrue(foreign.delete())
        store.discard()
        assertFalse(staging.exists())
    }

    @Test fun thrownDeleteCanRetry() {
        val cache = temp.newFolder("cache")
        var blocked = true
        val store = PrivateArchivePayloadStore.create(cache) { file ->
            if (blocked && file.name == "track.gpx") throw IOException("injected delete failure")
            file.delete()
        }
        store.createEntry("track.gpx").use { it.write(7) }
        val staging = File(cache, "personal-archive-restore").listFiles()!!.single()

        assertThrows(IOException::class.java) { store.discard() }
        assertTrue(File(staging, "track.gpx").isFile)
        assertThrows(IllegalStateException::class.java) { store.openEntry("track.gpx") }
        blocked = false
        store.discard()
        assertFalse(staging.exists())
    }

    @Test
    fun relativeCachePathSupportsNestedStagingAndCleanup() {
        val cache = temp.newFolder("cache")
        val relativeCache = File(File("").absoluteFile.toPath().relativize(cache.toPath()).toString())
        assertFalse(relativeCache.isAbsolute)
        val store = PrivateArchivePayloadStore.create(relativeCache)
        val path = "activities/activity/photos/photo.jpg"
        val bytes = byteArrayOf(1, 2, 3)
        store.createEntry(path).use { it.write(bytes) }
        assertArrayEquals(bytes, store.openEntry(path).use { it.readBytes() })
        store.discard()
        assertTrue(File(cache, "personal-archive-restore").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun invalidPathAndCleanupNeverRemoveOutsideFiles() {
        val cache = temp.newFolder("cache")
        val outside = temp.newFile("outside.txt")
        val store = PrivateArchivePayloadStore.create(cache)
        assertThrows(IllegalArgumentException::class.java) { store.createEntry("../outside.txt") }
        store.createEntry("activities/activity/track.gpx").use { it.write(1) }
        assertThrows(java.io.IOException::class.java) { store.createEntry("activities/activity/track.gpx") }
        store.discard()
        store.discard()
        assertTrue(outside.isFile)
        assertTrue(File(cache, "personal-archive-restore").listFiles().orEmpty().isEmpty())
    }
}
