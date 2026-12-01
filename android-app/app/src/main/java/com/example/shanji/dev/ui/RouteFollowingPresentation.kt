package com.example.shanji.dev.ui

import com.example.shanji.dev.navigation.RouteDirection
import com.example.shanji.dev.navigation.RouteFollowingResult
import com.example.shanji.dev.navigation.RouteFollowingStatus
import com.example.shanji.dev.navigation.RouteTraversalSnapshot
import java.util.Locale

internal data class RouteFollowingPresentation(val title: String, val detail: String, val progress: String?, val evidence: String? = null)

internal fun presentRouteFollowing(result: RouteFollowingResult?, chosenDirection: RouteDirection, enabled: Boolean = false): RouteFollowingPresentation {
    val pending = result?.reason == "OFF_ROUTE_PENDING"
    val distantMatch = result?.status == RouteFollowingStatus.MATCHED &&
        result.crossTrackMeters?.let { it.isFinite() && it >= 25.0 } == true
    val (title, detail) = if (pending) "正在核对是否偏离" to "位置超过当前偏离门限，但连续观测证据尚未达到提示条件；请核对周围环境。" else if (distantMatch) "距参考路线较远，尚未确认偏离" to "GPS位置与参考路线相距较远，但尚未满足确认偏离条件；定位仍有不确定性，请核对周围环境。" else when (result?.status) {
        null -> if (enabled) "等待路线位置" to "需要新的GPS确认位置；未确认时不提供路线进度。" else "尚未开始路线跟随" to "选择顺向或逆向后开始；仅在当前地图页面更新，离开页面即停止。"
        RouteFollowingStatus.WAITING -> "等待路线位置" to "需要新的GPS确认位置；未确认时不提供路线进度。"
        RouteFollowingStatus.MATCHED -> "已匹配参考路段" to "这是GPS位置与参考路线的几何匹配，实际精度未验证。"
        RouteFollowingStatus.AMBIGUOUS -> "路线位置无法判定" to "附近有多个相近路段，暂不选择其中一条，也不提供精细转向。"
        RouteFollowingStatus.QUALITY_INSUFFICIENT -> "定位质量不足" to "位置不确定程度不足以判断参考路段，请等待更合适的位置。"
        RouteFollowingStatus.OFF_ROUTE -> "疑似偏离参考路线" to "多次位置与参考路线距离较远；定位误差也可能导致此提示，请核对周围环境。"
        RouteFollowingStatus.STALE -> "路线位置已过期" to "缺少新鲜位置，暂停进度及偏离判断；不会补出缺测期间路线。"
        RouteFollowingStatus.UNAVAILABLE -> "路线跟随暂不可用" to "请确认GPS和精确位置权限已开启，再明确开始跟随。"
    }
    val progress = if (result?.status == RouteFollowingStatus.MATCHED && !result.ambiguity && !distantMatch &&
        result.progressMeters?.isFinite() == true && result.remainingMeters?.isFinite() == true) {
        val direction = if (chosenDirection == RouteDirection.REVERSE) "逆向" else "顺向"
        val segment = result.matchedSegmentIndex?.let { "第${it + 1}段，" }.orEmpty()
        "${segment}按${direction}参考路线：当前位置沿原段约${String.format(Locale.ROOT, "%.0f", result.progressMeters)}米，距本段目标约${String.format(Locale.ROOT, "%.0f", result.remainingMeters)}米。沿程不等于实际已走距离。"
    } else null
    val evidence = result?.takeIf { it.status !in setOf(RouteFollowingStatus.STALE, RouteFollowingStatus.UNAVAILABLE, RouteFollowingStatus.WAITING) }?.let {
        val distance = it.crossTrackMeters?.takeIf { value -> value.isFinite() && value >= 0 }?.let { value ->
            "距参考路线约${String.format(Locale.ROOT, "%.0f", value)}米" }
        val threshold = it.deviationThresholdMeters?.takeIf { value -> value.isFinite() && value > 0 }?.let { value ->
            "当前偏离门限约${String.format(Locale.ROOT, "%.0f", value)}米（随报告精度调整）" }
        listOfNotNull(distance, threshold, if (pending && it.outsideObservationCount > 0)
            "已收到${it.outsideObservationCount}次超门限观测，持续时间也需满足条件" else null)
            .takeIf { values -> values.isNotEmpty() }?.joinToString("；")
    }
    return RouteFollowingPresentation(title, detail, progress, evidence)
}

internal fun presentRouteTraversal(traversal: RouteTraversalSnapshot): String {
    val amount = traversal.confirmedMeters.takeIf { it.isFinite() && it >= 0 }
        ?.let { String.format(Locale.ROOT, "%.0f", it) }
    val waiting = amount == "0" && traversal.reason in setOf("NO_CONFIRMED_INTERVAL", "WAITING_FOR_CONTINUOUS_PAIR", "ANCHOR_INTERRUPTED", "GAP_OR_JUMP_REJECTED")
    val stability = when (traversal.reason) {
        "QUALITY_INSUFFICIENT" -> "定位与路线匹配暂不够稳定，保留已确认路段。"
        "WAITING_FOR_CONTINUOUS_PAIR", "NO_CONFIRMED_INTERVAL" -> "等待连续位置确认经过路段。"
        "ANCHOR_INTERRUPTED", "GAP_OR_JUMP_REJECTED" -> "连续位置确认已中断，保留已有路段，不补绘缺测期间路线。"
        else -> ""
    }
    return (if (waiting) "尚未确认连续经过路段，不能据此判断实际没有行走。" else if (amount != null) "本次已确认经过约${amount}米。" else "本次经过长度暂不可用。") + stability +
        "GPS与路线匹配估计，不是实际测绘距离或全程完成率。" +
        if (traversal.limited) "显示已达上限，后续经过暂不继续累加。" else ""
}
