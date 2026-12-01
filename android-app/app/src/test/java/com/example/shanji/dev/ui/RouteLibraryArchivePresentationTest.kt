package com.example.shanji.dev.ui

import com.example.shanji.dev.data.PersonalArchiveExportException
import org.junit.Assert.*
import org.junit.Test

class RouteLibraryArchivePresentationTest {
    @Test fun routeOnlyResultDoesNotPromiseACompletePersonalBackupAndKeepsCleanupWarning() {
        val message = personalArchiveSuccessMessage(true, routesOnly = true)
        assertTrue(message.contains("仅包含个人路线"))
        assertTrue(message.contains("不含活动、活动参考快照、照片或备注"))
        assertTrue(message.contains("不是完整个人档案备份"))
        assertTrue(message.contains("原始GPX"))
        assertFalse(message.contains("本机临时文件未能清理"))
        assertTrue(personalArchiveSuccessMessage(false, routesOnly = true).contains("本机临时文件未能清理"))
        assertTrue(personalArchiveSuccessMessage(true).contains("包含个人徒步轨迹与照片"))
    }

    @Test fun emptyRouteLibraryGivesAnActionableMessageWithoutClaimingAnExport() {
        val message = personalArchivePreparationErrorMessage(PersonalArchiveExportException("NO_PERSONAL_ROUTES"))
        assertTrue(message.contains("个人路线库为空"))
        assertTrue(message.contains("未生成"))
        assertTrue(message.contains("导入或另存路线"))
    }
    @Test fun exportCapacityFailureDoesNotLookLikeASuccessOrAskToDeleteData() {
        for (code in listOf("MANIFEST_SIZE_LIMIT", "ROUTE_COUNT_LIMIT", "ENTRY_SIZE_LIMIT",
                "TOTAL_UNCOMPRESSED_SIZE_LIMIT", "ARCHIVE_SIZE_LIMIT", "MANIFEST_JSON_COMPLEXITY_LIMIT")) {
            val message = personalArchivePreparationErrorMessage(PersonalArchiveExportException("ARCHIVE_WRITER_$code"))
            assertTrue(message.contains("超过当前恢复容量"))
            assertTrue(message.contains("未生成可用档案包"))
            assertTrue(message.contains("现有资料未更改"))
            assertFalse(message.contains("删除"))
        }
    }

    @Test fun selectedScopeHasItsOwnSuccessCountAndChangedTargetsAskForReconfirmation() {
        val message = personalArchiveSuccessMessage(true, routesOnly = true, selectedRouteCount = 2)
        assertTrue(message.startsWith("所选 2 条路线档案包已保存"))
        assertFalse(message.startsWith("路线库档案包已保存"))
        assertTrue(message.contains("不含活动"))
        val changed = personalArchivePreparationErrorMessage(PersonalArchiveExportException("ROUTE_SELECTION_CHANGED"))
        assertTrue(changed.contains("未生成档案包"))
        assertTrue(changed.contains("刷新并重新确认"))
        assertTrue(personalArchivePreparationErrorMessage(PersonalArchiveExportException("INVALID_ROUTE_SELECTION")).contains("重新选择"))
    }

}
