package com.example.shanji.dev.ui

import com.example.shanji.dev.data.ActivityRouteSnapshotRow
import com.example.shanji.dev.domain.track.sha256
import org.junit.Assert.*
import org.junit.Test

class ReferenceSnapshotPreviewEligibilityTest {
    private val bytes = "synthetic independent snapshot".toByteArray()
    private fun snapshot() = ActivityRouteSnapshotRow("session-a", "referenced", 1,
        "deleted-route", "At start", 3, bytes, sha256(bytes), "remote", "v1", sha256(bytes))
    private fun identity(value: ActivityRouteSnapshotRow?, selected: String? = "session-a",
        loaded: Boolean = true, failed: Boolean = false) = referenceSnapshotPreviewIdentity(value, selected, loaded, failed)

    @Test fun validIndependentBytesEnableOnlyTheirActivityIdentity() {
        val value = snapshot()
        assertEquals("reference:session-a:3:${sha256(bytes)}", identity(value))
        assertNull(identity(value, selected = "session-b"))
        assertNull(identity(value, selected = null))
        assertNull(identity(value.copy(sessionId = ""), selected = ""))
        // Current route existence or changes are irrelevant: this helper only accepts the saved bytes.
        assertEquals(identity(value), identity(value.copy(routeId = "another-deleted-route")))
    }

    @Test fun unknownNoneLoadingReadFailureAndInvalidStateDoNotEnablePreview() {
        assertNull(identity(null))
        assertNull(identity(ActivityRouteSnapshotRow("session-a", "none", 1)))
        assertNull(identity(snapshot(), loaded = false))
        assertNull(identity(snapshot(), failed = true))
        assertNull(identity(snapshot().copy(referenceState = "unknown")))
    }

    @Test fun corruptOrIncompleteSnapshotCannotEnablePreview() {
        for (value in listOf(
            snapshot().copy(gpxBytes = byteArrayOf(0)), snapshot().copy(gpxBytes = null),
            snapshot().copy(sha256 = null), snapshot().copy(sha256 = "bad"),
            snapshot().copy(localRevision = 0), snapshot().copy(localRevision = null),
            snapshot().copy(routeId = null), snapshot().copy(title = ""),
            snapshot().copy(gpxBytes = byteArrayOf(), sha256 = sha256(byteArrayOf())),
        )) assertNull(identity(value))
        val excessive = ByteArray(1024 * 1024 + 1)
        assertNull(identity(snapshot().copy(gpxBytes = excessive, sha256 = sha256(excessive))))
    }

    @Test fun revisionHashAndSessionSeparatePreviewState() {
        val original = snapshot()
        assertNotEquals(identity(original), identity(original.copy(localRevision = 4)))
        val differentBytes = bytes + byteArrayOf(0)
        assertNotEquals(identity(original), identity(original.copy(gpxBytes = differentBytes, sha256 = sha256(differentBytes))))
        assertNotEquals(identity(original), identity(original.copy(sessionId = "session-b"), selected = "session-b"))
        assertNull(identity(null, selected = "session-b", loaded = false))
    }
}
