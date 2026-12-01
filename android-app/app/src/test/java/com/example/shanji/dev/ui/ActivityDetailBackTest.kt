package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test

class ActivityDetailBackTest {
    @Test fun idleDetailCanReturnToList() {
        assertTrue(activityDetailCanReturn(busy = false, loading = false))
    }

    @Test fun saveOrImportBlocksReturn() {
        assertFalse(activityDetailCanReturn(busy = true, loading = false))
        assertFalse(activityDetailCanReturn(busy = true, loading = true))
    }

    @Test fun refreshBlocksReturnUntilComplete() {
        assertFalse(activityDetailCanReturn(busy = false, loading = true))
    }
}
