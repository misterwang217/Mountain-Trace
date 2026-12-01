package com.example.shanji.dev.ui

import com.example.shanji.dev.navigation.NavigationStatus
import com.example.shanji.dev.ui.map.MAP_LOCATION_MAX_AGE_NANOS

internal data class NavigationLocationPresentation(
    val title: String,
    val detail: String,
    val requestSummary: String?,
    val receiveDelayNanos: Long?,
    val publishDelayNanos: Long?,
)

/** Presentation never upgrades reported accuracy into verified position quality. */
internal fun presentNavigationLocation(state: MapScreenState, nowNanos: Long): NavigationLocationPresentation {
    val snapshot = runCatching { state.navigationSnapshot.expireAt(nowNanos, MAP_LOCATION_MAX_AGE_NANOS) }
        .getOrNull()
    val diagnostic = state.locationDiagnostics
    val (title, detail) = when {
        state.awaitingLocationPermission -> "等待位置权限" to "允许位置访问后才可获取位置。"
        state.locating && diagnostic?.gpsProviderEnabled == false -> "等待GPS恢复" to "GPS暂不可用；网络位置只供地图参考。等待到期后需重新定位。"
        state.locating && (diagnostic?.rejected ?: 0L) > 0L -> "位置质量不足" to "已收到未通过检查的位置，正在等待新鲜位置确认；最长等待30秒。"
        state.locating -> "正在等待位置" to "正在等待新鲜观测及连续确认；最长等待30秒。"
        snapshot == null -> "定位不可用" to "位置时间无法确认，请重新定位。"
        snapshot.status == NavigationStatus.STALE -> "位置已过期" to "地图仅保留上次位置，不代表当前所在位置；请重新定位。"
        snapshot.status == NavigationStatus.UNCERTAIN && snapshot.fix != null -> "已收到GPS位置" to (if (state.routeFollowingEnabled) "位置较新，实际精度未验证；正在当前地图页面跟随参考路线。" else "位置较新，实际精度未验证；本次为一次定位。")
        state.displayOnlyLocationFix != null -> "参考位置，导航不可用" to "网络或来源未确认的位置只供地图参考，不能替代GPS导航位置。"
        snapshot.reason.contains("GPS") -> "等待GPS恢复" to "GPS暂不可用。开启GPS后请重新定位，需要新的位置确认。"
        snapshot.status == NavigationStatus.WAITING -> "尚未取得位置" to "点击定位当前位置获取一次位置。"
        else -> "定位不可用" to (state.locationMessage ?: "需要重新定位后取得新鲜位置。")
    }
    val summary = diagnostic?.let {
        val ratio = if (it.observedCallbacks > 0L) "，本次请求采纳比例${(it.accepted.toDouble() * 100.0 / it.observedCallbacks).toInt()}%" else "，尚未收到位置"
        val gap = it.longestGapNanos?.let { duration -> "，本次最长等待${duration / 1_000_000_000L}秒" }.orEmpty()
        val rejection = if (it.rejected > 0L) {
            val reason = when (it.lastRejectionReason) {
                "LOCATION_ACCESS_CHANGED" -> "位置权限或系统定位状态已改变"
                "REQUEST_TIMEOUT" -> "回调到达时本次请求已超时"
                "GPS_INELIGIBLE" -> "GPS来源当前不可用，或观测早于本次有效订阅"
                "NETWORK_INELIGIBLE" -> "网络定位来源当前不可用，或观测早于本次有效订阅"
                "INVALID_OR_STALE_OBSERVATION" -> "观测时间或报告精度无效、位置已陈旧，或来自模拟定位"
                "INVALID_COORDINATE" -> "位置坐标无效"
                "GPS_OUT_OF_ORDER" -> "GPS观测重复或时间倒序"
                "GPS_REPORTED_ACCURACY_TOO_WIDE" -> "GPS报告的误差范围大于20米，不满足显示筛选条件"
                "UI_PUBLICATION_REJECTED" -> "位置未通过页面最终发布检查，或发布前请求已取消"
                else -> "具体原因未确认"
            }
            "本次最近一次拒绝：$reason。"
        } else ""
        "本次请求：采纳${it.accepted}，拒绝${it.rejected}，待确认或未知${it.unknown}$ratio$gap。${rejection}仅统计收到的位置，不代表实际精度或全程覆盖。"
    }
    val fix = snapshot?.fix
    val receiveDelay = fix?.let { it.receivedElapsedRealtimeNanos - it.observedElapsedRealtimeNanos }
    val publishDelay = fix?.let { observation -> state.publishedAtElapsedNanos?.let { published ->
        (published - observation.receivedElapsedRealtimeNanos).takeIf { published >= observation.receivedElapsedRealtimeNanos }
    } }
    return NavigationLocationPresentation(title, detail, summary, receiveDelay, publishDelay)
}
