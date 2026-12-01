package com.example.shanji.dev.ui

import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PersonalArchiveSaveTest {
    private val appId = "com.example.shanji.dev"
    private val external = Uri.parse("content://documents/document/archive.zip")
    private val bytes = "synthetic personal archive bytes".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    @Test fun ownProviderBlockedBeforeOpening() {
        assertBlocked(Uri.parse("content://$appId.gpxshare/recorded_gpx/existing.gpx"))
        assertBlocked(Uri.parse("content://$appId.gpxshare/imported_gpx/existing.gpx"))
        assertBlocked(Uri.parse("content://0@$appId.gpxshare/imported_gpx/existing.gpx"))
    }

    @Test fun fileUriBlockedBeforeOpening() {
        assertBlocked(Uri.parse("file:///data/user/0/$appId/files/tracks/recorded/existing.gpx"))
        assertBlocked(Uri.parse("file:///data/user/0/$appId/databases/imports.db"))
    }

    @Test fun malformedDestinationBlocked() {
        assertBlocked(Uri.parse("content:///archive.zip"))
        assertBlocked(Uri.parse("https://documents/archive.zip"))
    }

    @Test fun externalCopyClosesBothStreams() {
        var sourceClosed = false
        var targetClosed = false
        val source = object : ByteArrayInputStream(bytes) {
            override fun close() { sourceClosed = true; super.close() }
        }
        val target = object : ByteArrayOutputStream() {
            override fun close() { targetClosed = true; super.close() }
        }
        assertEquals(bytes.size.toLong(), saveVerifiedPersonalArchive(
            external, appId, { source }, { target }, bytes.size.toLong(), hash,
        ))
        assertArrayEquals(bytes, target.toByteArray())
        assertTrue(sourceClosed)
        assertTrue(targetClosed)
    }

    @Test fun missingSourceDoesNotOpenTarget() {
        var targetOpened = false
        assertThrows(IOException::class.java) {
            saveVerifiedPersonalArchive(external, appId, { null }, {
                targetOpened = true
                ByteArrayOutputStream()
            }, bytes.size.toLong(), hash)
        }
        assertFalse(targetOpened)
    }

    @Test fun missingTargetClosesSource() {
        var sourceClosed = false
        val source = object : ByteArrayInputStream(bytes) {
            override fun close() { sourceClosed = true; super.close() }
        }
        assertThrows(IOException::class.java) {
            saveVerifiedPersonalArchive(external, appId, { source }, { null }, bytes.size.toLong(), hash)
        }
        assertTrue(sourceClosed)
    }

    @Test fun writeFailureCannotSucceed() = assertCopyFailure(object : ByteArrayOutputStream() {
        override fun write(buffer: ByteArray, offset: Int, length: Int) { throw IOException("WRITE_FAILED") }
    })

    @Test fun flushFailureCannotSucceed() = assertCopyFailure(object : ByteArrayOutputStream() {
        override fun flush() { throw IOException("FLUSH_FAILED") }
    })

    @Test fun closeFailureCannotSucceed() = assertCopyFailure(object : ByteArrayOutputStream() {
        override fun close() { throw IOException("CLOSE_FAILED") }
    })

    @Test fun readFailureClosesBothStreams() {
        var sourceClosed = false
        var targetClosed = false
        val source = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int { throw IOException("READ_FAILED") }
            override fun close() { sourceClosed = true; super.close() }
        }
        val target = object : ByteArrayOutputStream() {
            override fun close() { targetClosed = true; super.close() }
        }
        assertThrows(IOException::class.java) {
            saveVerifiedPersonalArchive(external, appId, { source }, { target }, bytes.size.toLong(), hash)
        }
        assertTrue(sourceClosed)
        assertTrue(targetClosed)
    }

    @Test fun sizeAndHashMismatchCannotSucceed() {
        listOf(bytes.size.toLong() + 1 to hash, bytes.size.toLong() to "0".repeat(64)).forEach { (size, digest) ->
            assertThrows(IOException::class.java) {
                saveVerifiedPersonalArchive(external, appId, { ByteArrayInputStream(bytes) },
                    { ByteArrayOutputStream() }, size, digest)
            }
        }
    }

    private fun assertBlocked(uri: Uri) {
        var sourceOpened = false
        var targetOpened = false
        assertThrows(IOException::class.java) {
            saveVerifiedPersonalArchive(uri, appId, {
                sourceOpened = true
                ByteArrayInputStream(bytes)
            }, {
                targetOpened = true
                ByteArrayOutputStream()
            }, bytes.size.toLong(), hash)
        }
        assertFalse(sourceOpened)
        assertFalse(targetOpened)
    }

    private fun assertCopyFailure(target: ByteArrayOutputStream) {
        var sourceClosed = false
        val source = object : ByteArrayInputStream(bytes) {
            override fun close() { sourceClosed = true; super.close() }
        }
        assertThrows(IOException::class.java) {
            saveVerifiedPersonalArchive(external, appId, { source }, { target }, bytes.size.toLong(), hash)
        }
        assertTrue(sourceClosed)
    }
}
