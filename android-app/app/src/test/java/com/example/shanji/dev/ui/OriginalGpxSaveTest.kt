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
class OriginalGpxSaveTest {
    private val bytes = "<gpx>synthetic original</gpx>".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    @Test fun destinationCannotPointBackToOurPrivateSourceProvider() {
        assertTrue(isSafeOriginalGpxDestination(Uri.parse("content://documents/document/file"), "com.example.shanji.dev"))
        assertTrue(isSafeOriginalGpxDestination(Uri.parse("content://10@documents/document/file"), "com.example.shanji.dev"))
        assertFalse(isSafeOriginalGpxDestination(Uri.parse("content://com.example.shanji.dev.gpxshare/imported/file"), "com.example.shanji.dev"))
        assertFalse(isSafeOriginalGpxDestination(Uri.parse("content://0@com.example.shanji.dev.gpxshare/imported/file"), "com.example.shanji.dev"))
        assertFalse(isSafeOriginalGpxDestination(Uri.parse("file:///private/track.gpx"), "com.example.shanji.dev"))
        assertFalse(isSafeOriginalGpxDestination(Uri.parse("content:///file"), "com.example.shanji.dev"))
    }

    @Test fun successfulCopyPreservesExactOriginalBytesAndClosesStreams() {
        var sourceClosed = false
        var destinationClosed = false
        val source = object : ByteArrayInputStream(bytes) { override fun close() { sourceClosed = true; super.close() } }
        val target = object : ByteArrayOutputStream() { override fun close() { destinationClosed = true; super.close() } }
        assertEquals(bytes.size.toLong(), saveVerifiedOriginalGpx({ source }, { target }, bytes.size.toLong(), hash))
        assertArrayEquals(bytes, target.toByteArray())
        assertTrue(sourceClosed)
        assertTrue(destinationClosed)
    }

    @Test fun inaccessibleSourceDoesNotOpenOrTruncateDestination() {
        var opened = false
        assertThrows(IOException::class.java) {
            saveVerifiedOriginalGpx({ null }, { opened = true; ByteArrayOutputStream() }, bytes.size.toLong(), hash)
        }
        assertFalse(opened)
    }

    @Test fun mismatchedSizeAndHashCannotReportSuccess() {
        assertThrows(IOException::class.java) {
            saveVerifiedOriginalGpx({ ByteArrayInputStream(bytes) }, { ByteArrayOutputStream() }, bytes.size.toLong() + 1, hash)
        }
        assertThrows(IOException::class.java) {
            saveVerifiedOriginalGpx({ ByteArrayInputStream(bytes) }, { ByteArrayOutputStream() }, bytes.size.toLong(), "0".repeat(64))
        }
    }

    @Test fun writeFailureClosesSourceAndWarnsWithoutExposingPrivateDetails() {
        var closed = false
        val source = object : ByteArrayInputStream(bytes) { override fun close() { closed = true; super.close() } }
        assertThrows(IOException::class.java) {
            saveVerifiedOriginalGpx({ source }, { object : ByteArrayOutputStream() {
                override fun write(buffer: ByteArray, offset: Int, length: Int) { throw IOException("private content://path") }
            } }, bytes.size.toLong(), hash)
        }
        assertTrue(closed)
        assertTrue(ORIGINAL_GPX_SAVE_FAILURE.contains("目标文件可能不完整"))
        assertFalse(ORIGINAL_GPX_SAVE_FAILURE.contains("content://"))
    }
}
