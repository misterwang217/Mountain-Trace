package com.example.shanji.dev.ui

import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class DistributionStatusControllerTest {
    @Test fun manualOnlyThenSuccessAndFailureReplacesPriorStatusWithUnknown() {
        var result = "published"
        var fail = false
        var calls = 0
        var state = DistributionReadback()
        val c = DistributionStatusController({ calls++; if (fail) error("offline") else result }, { true },
            Executor { it.run() }, { it() }, { 123L }, { state = it })
        assertEquals(0, calls)
        c.refresh()
        assertEquals("published", state.state)
        assertEquals(123L, state.at)
        fail = true
        c.refresh()
        assertNull(state.state)
        assertFalse(state.busy)
    }
    @Test fun closeAndBackgroundInvalidateLateCallbacks() {
        val posts = mutableListOf<() -> Unit>()
        var state = DistributionReadback()
        val c = DistributionStatusController({ "removed" }, { true }, Executor { it.run() },
            { posts += it }, { 123L }, { state = it })
        c.refresh(); c.clear(); posts.removeAt(0)()
        assertNull(state.state)
        c.refresh(); c.close(); posts.removeAt(0)()
        assertNull(state.state)
    }
    @Test fun accountChangeDiscardsReadback() {
        var current = true
        val posts = mutableListOf<() -> Unit>()
        var state = DistributionReadback()
        val c = DistributionStatusController({ "withdrawn" }, { current }, Executor { it.run() },
            { posts += it }, { 123L }, { state = it })
        c.refresh(); current = false; posts.single()()
        assertNull(state.state)
        assertNull(state.at)
    }
}
