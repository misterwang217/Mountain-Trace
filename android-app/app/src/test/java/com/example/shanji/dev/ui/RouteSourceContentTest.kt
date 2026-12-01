package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class RouteSourceContentTest {
    private val hash = "a".repeat(64)
    @Test fun originalAndModifiedContentHaveDistinctSavedDigestLabels() {
        assertEquals("此副本内容与来源版本一致（按已保存摘要比对）。",
            routeSourceContentLabel("route", "version", hash, hash))
        assertEquals("此副本内容已在本地修改；来源仅用于追溯原版本（按已保存摘要比对）。",
            routeSourceContentLabel("route", "version", hash, "b".repeat(64)))
    }
    @Test fun localImportDoesNotClaimCommunityProvenance() {
        assertNull(routeSourceContentLabel(null, null, null, hash))
    }
    @Test fun partialOrInvalidSourceCannotClaimMatchingContent() {
        val unknown = "来源信息不完整，内容与来源版本的关系未知。"
        assertEquals(unknown, routeSourceContentLabel(null, "version", hash, hash))
        assertEquals(unknown, routeSourceContentLabel(" ", "version", hash, hash))
        assertEquals(unknown, routeSourceContentLabel("route", null, hash, hash))
        assertEquals(unknown, routeSourceContentLabel("route", "version", null, hash))
        assertEquals(unknown, routeSourceContentLabel("route", "version", "invalid", "invalid"))
        assertEquals(unknown, routeSourceContentLabel("route", "version", hash, null))
    }
}
