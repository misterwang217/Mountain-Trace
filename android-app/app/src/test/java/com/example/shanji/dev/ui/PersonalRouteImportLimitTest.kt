package com.example.shanji.dev.ui

import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalRouteImportLimitTest {
    @Test fun exactlyOneMiBIsAcceptedWithoutTruncation() {
        val bytes = ByteArray(PERSONAL_ROUTE_MAX_BYTES) { (it % 251).toByte() }
        assertArrayEquals(bytes, readPersonalRouteBytes(bytes.inputStream()))
    }

    @Test fun unboundedProviderIsStoppedBeforeUnboundedAllocation() {
        var consumed = 0
        val source = object : InputStream() {
            override fun read(): Int { consumed++; return 1 }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                consumed += length
                buffer.fill(1, offset, offset + length)
                return length
            }
        }
        var refused = false
        try { readPersonalRouteBytes(source) } catch (_: IllegalArgumentException) { refused = true }
        assertTrue(refused)
        assertTrue(consumed <= PERSONAL_ROUTE_MAX_BYTES + 8192)
    }

    @Test fun activityCopyRefusesWrongSizeOrHashWithoutChangingInput() {
        val bytes = "synthetic-activity-gpx".toByteArray()
        val hash = com.example.shanji.dev.domain.track.sha256(bytes)
        assertArrayEquals(bytes, checkedPersonalRouteSourceBytes(bytes.inputStream(), bytes.size.toLong(), hash))
        for ((size, expected) in listOf(bytes.size.toLong() + 1 to hash, bytes.size.toLong() to "0".repeat(64))) {
            var refused = false
            try { checkedPersonalRouteSourceBytes(bytes.inputStream(), size, expected) } catch (_: IllegalStateException) { refused = true }
            assertTrue(refused)
        }
        assertArrayEquals("synthetic-activity-gpx".toByteArray(), bytes)
    }
}
