package com.example.shanji.dev.ui

import com.example.shanji.dev.data.ArchiveRouteRestoreDecision
import com.example.shanji.dev.data.ArchiveRouteRestoreOutcome

internal fun archiveRouteRestoreDecisionText(item: ArchiveRouteRestoreDecision): String {
    val action = when (item.outcome) {
        ArchiveRouteRestoreOutcome.ADD -> "将新增：独立保存这条路线。"
        ArchiveRouteRestoreOutcome.EXISTING -> "将跳过：本机已有身份、保存信息和原始文件一致的路线。"
        ArchiveRouteRestoreOutcome.ID_CONFLICT -> "将跳过：同一路线标识的本机内容或保存信息不同，保留本机版本。"
        ArchiveRouteRestoreOutcome.SOURCE_CONFLICT -> "将跳过：本机另一条路线已使用相同社区来源版本。"
        ArchiveRouteRestoreOutcome.DUPLICATE_SOURCE -> "将跳过：包内前面一条待新增路线已使用相同社区来源版本。"
    }
    return "${item.title} · 本地修订 ${item.revision}\n$action\n路线标识：${item.id}"
}
