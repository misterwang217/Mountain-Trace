package com.example.shanji.dev.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppTabTest {
    @Test
    fun topLevelTabsKeepTheirStableOrderAndUniqueRoutes() {
        assertEquals(
            listOf("home", "map", "record", "profile"),
            AppTab.entries.map(AppTab::route),
        )
        assertEquals(4, AppTab.entries.map(AppTab::route).distinct().size)
        assertEquals(listOf("首页", "地图", "记录", "我的"), AppTab.entries.map(AppTab::label))
    }

    @Test
    fun historyRefreshRunsWhenOpeningHomeMapOrProfileFromAnotherTab() {
        assertFalse(shouldRefreshImportLibraryOnTabChange(AppTab.HOME, AppTab.HOME))
        assertTrue(shouldRefreshImportLibraryOnTabChange(AppTab.RECORD, AppTab.HOME))
        assertTrue(shouldRefreshImportLibraryOnTabChange(AppTab.MAP, AppTab.HOME))
        assertTrue(shouldRefreshImportLibraryOnTabChange(AppTab.HOME, AppTab.MAP))
        assertFalse(shouldRefreshImportLibraryOnTabChange(AppTab.MAP, AppTab.MAP))
        assertTrue(shouldRefreshImportLibraryOnTabChange(AppTab.HOME, AppTab.PROFILE))
        assertTrue(shouldRefreshImportLibraryOnTabChange(AppTab.RECORD, AppTab.PROFILE))
        assertFalse(shouldRefreshImportLibraryOnTabChange(AppTab.HOME, AppTab.RECORD))
        assertFalse(shouldRefreshImportLibraryOnTabChange(AppTab.PROFILE, AppTab.PROFILE))
    }

    @Test
    fun localImportMapRecordingAndProfileAreConnected() {
        assertEquals(PageConnectionState.LOCAL_IMPORT, pageCopyFor(AppTab.HOME).connectionState)
        assertEquals(PageConnectionState.LOCAL_RECORDING, pageCopyFor(AppTab.RECORD).connectionState)
        assertEquals(PageConnectionState.LOCAL_PROFILE, pageCopyFor(AppTab.PROFILE).connectionState)
        assertEquals(PageConnectionState.LOCAL_MAP, pageCopyFor(AppTab.MAP).connectionState)
        assertEquals("手机 GPS 记录", pageCopyFor(AppTab.RECORD).title)
        assertEquals("我的徒步", pageCopyFor(AppTab.PROFILE).title)
        assertTrue(pageCopyFor(AppTab.PROFILE).description.contains("本机活动累计"))
        assertEquals("地图与轨迹", pageCopyFor(AppTab.MAP).title)
        assertTrue(pageCopyFor(AppTab.MAP).description.contains("征求同意"))
    }
}
