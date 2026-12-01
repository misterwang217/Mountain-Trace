package com.example.shanji.dev.ui

import com.example.shanji.dev.data.ArchiveRouteRestoreDecision
import com.example.shanji.dev.data.ArchiveRouteRestoreOutcome
import org.junit.Assert.*
import org.junit.Test

class ArchiveRouteRestorePresentationTest {
    @Test fun decisionsExplainDifferentOutcomesAndKeepTheExactIncomingIdentity() {
        val reasons = mapOf(
            ArchiveRouteRestoreOutcome.ADD to "将新增",
            ArchiveRouteRestoreOutcome.EXISTING to "保存信息和原始文件一致",
            ArchiveRouteRestoreOutcome.ID_CONFLICT to "内容或保存信息不同",
            ArchiveRouteRestoreOutcome.SOURCE_CONFLICT to "本机另一条路线",
            ArchiveRouteRestoreOutcome.DUPLICATE_SOURCE to "包内前面一条待新增路线")
        reasons.forEach { (outcome, reason) ->
            val item = ArchiveRouteRestoreDecision("incoming-id", "山路副本", 7, outcome)
            val text = archiveRouteRestoreDecisionText(item)
            assertTrue(text.contains(reason))
            assertTrue(text.contains("山路副本 · 本地修订 7"))
            assertTrue(text.contains("路线标识：incoming-id"))
            if (outcome != ArchiveRouteRestoreOutcome.ADD) assertTrue(text.contains("将跳过"))
        }
    }
}
