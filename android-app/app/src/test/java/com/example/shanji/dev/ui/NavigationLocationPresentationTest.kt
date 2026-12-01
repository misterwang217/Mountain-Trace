package com.example.shanji.dev.ui

import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.navigation.*
import com.example.shanji.dev.ui.map.*
import org.junit.Assert.*
import org.junit.Test

class NavigationLocationPresentationTest {
    private val fix = NavigationFix(Wgs84Coordinate(30.0, 120.0), 1_000_000_000L,
        1_200_000_000L, NavigationFixSource.SYSTEM_GPS, 1L, reportedAccuracyMeters = 8f,
        algorithmVersion = "test")
    private fun gps() = MapScreenState(navigationSnapshot = NavigationSnapshot(fix,
        NavigationStatus.UNCERTAIN, "SYSTEM_GPS_UNCALIBRATED"), publishedAtElapsedNanos = 1_500_000_000L)

    @Test fun freshGpsDoesNotClaimVerifiedAccuracyAndKeepsSeparateDelays() {
        val result = presentNavigationLocation(gps(), 2_000_000_000L)
        assertEquals("已收到GPS位置", result.title)
        assertTrue(result.detail.contains("实际精度未验证"))
        assertEquals(200_000_000L, result.receiveDelayNanos)
        assertEquals(300_000_000L, result.publishDelayNanos)
        assertNull(result.requestSummary)
    }
    @Test fun ageUsesOriginalObservationWithoutRefreshingItAtDisplay() {
        val state = gps()
        assertEquals("已收到GPS位置", presentNavigationLocation(state, 11_000_000_000L).title)
        assertEquals("位置已过期", presentNavigationLocation(state, 11_000_000_001L).title)
        assertSame(fix, state.navigationSnapshot.fix)
    }
    @Test fun futureClockIsUnavailableAndInvalidPublishDelayRemainsUnknown() {
        assertEquals("定位不可用", presentNavigationLocation(gps(), 1_100_000_000L).title)
        assertNull(presentNavigationLocation(gps().copy(publishedAtElapsedNanos = 1_100_000_000L), 2_000_000_000L).publishDelayNanos)
    }
    @Test fun displayOnlyLocationNeverLooksLikeGpsNavigation() {
        val state = MapScreenState(navigationSnapshot = NavigationSnapshot(null, NavigationStatus.UNAVAILABLE,
            "DISPLAY_ONLY_SOURCE"), displayOnlyLocationFix = MapLocationFix(Wgs84Coordinate(30.0, 120.0), 100f, false))
        assertEquals("参考位置，导航不可用", presentNavigationLocation(state, 0L).title)
    }
    @Test fun waitingDistinguishesPermissionGpsOffAndRejectedQuality() {
        assertEquals("等待位置权限", presentNavigationLocation(MapScreenState(awaitingLocationPermission = true), 0L).title)
        val waiting = MapScreenState(locating = true, locationDiagnostics = MapLocationDiagnostics(
            requestGeneration = 1L, observedCallbacks = 1L, rejected = 1L, gpsProviderEnabled = true))
        assertEquals("位置质量不足", presentNavigationLocation(waiting, 0L).title)
        assertEquals("等待GPS恢复", presentNavigationLocation(waiting.copy(locationDiagnostics = waiting.locationDiagnostics!!.copy(gpsProviderEnabled = false)), 0L).title)
    }
    @Test fun unknownStaysInDenominatorAndZeroCallbacksDoNotInventRatio() {
        val diagnostics = MapLocationDiagnostics(requestGeneration = 1L, observedCallbacks = 4L,
            accepted = 1L, rejected = 1L, unknown = 2L, longestGapNanos = 5_000_000_000L)
        val text = presentNavigationLocation(gps().copy(locationDiagnostics = diagnostics), 2_000_000_000L).requestSummary!!
        assertTrue(text.contains("采纳比例25%"))
        assertTrue(text.contains("待确认或未知2"))
        assertTrue(text.contains("本次最长等待5秒"))
        val empty = presentNavigationLocation(MapScreenState(locationDiagnostics = MapLocationDiagnostics(2L)), 0L).requestSummary!!
        assertTrue(empty.contains("尚未收到位置"))
        assertFalse(empty.contains("比例"))
    }
    @Test fun pausedAndCancelledCannotLookFreshWithoutAnObservation() {
        val stopped = MapScreenState(navigationSnapshot = NavigationSnapshot(null, NavigationStatus.UNAVAILABLE,
            "CANCELLED"), locationMessage = "已取消定位。")
        assertEquals("定位不可用", presentNavigationLocation(stopped, 0L).title)
        assertEquals("已取消定位。", presentNavigationLocation(stopped, 0L).detail)
    }

    @Test fun rejectionReasonsRemainSpecificWithoutClaimingActualAccuracy() {
        val reasons = mapOf(
            "LOCATION_ACCESS_CHANGED" to "位置权限或系统定位状态已改变",
            "REQUEST_TIMEOUT" to "回调到达时本次请求已超时",
            "GPS_INELIGIBLE" to "GPS来源当前不可用，或观测早于本次有效订阅",
            "NETWORK_INELIGIBLE" to "网络定位来源当前不可用，或观测早于本次有效订阅",
            "INVALID_OR_STALE_OBSERVATION" to "观测时间或报告精度无效、位置已陈旧，或来自模拟定位",
            "INVALID_COORDINATE" to "位置坐标无效",
            "GPS_OUT_OF_ORDER" to "GPS观测重复或时间倒序",
            "GPS_REPORTED_ACCURACY_TOO_WIDE" to "GPS报告的误差范围大于20米，不满足显示筛选条件",
            "UI_PUBLICATION_REJECTED" to "位置未通过页面最终发布检查，或发布前请求已取消",
        )
        for ((reason, explanation) in reasons) {
            val diagnostics = MapLocationDiagnostics(7L, observedCallbacks = 2L, rejected = 1L,
                unknown = 1L, lastRejectionReason = reason)
            val state = MapScreenState(locating = true, locationDiagnostics = diagnostics)
            val result = presentNavigationLocation(state, 0L)
            assertTrue(reason, result.requestSummary!!.contains("本次最近一次拒绝：$explanation。"))
            assertTrue(result.requestSummary.contains("不代表实际精度或全程覆盖"))
            assertEquals("位置质量不足", result.title)
            assertSame(diagnostics, state.locationDiagnostics)
        }
    }

    @Test fun unspecifiedRejectionDoesNotInventCauseOrExposeInternalCodes() {
        for (reason in listOf(null, "NEW_INTERNAL_REASON")) {
            val result = presentNavigationLocation(MapScreenState(locationDiagnostics =
                MapLocationDiagnostics(8L, observedCallbacks = 1L, rejected = 1L,
                    lastRejectionReason = reason)), 0L)
            assertTrue(result.requestSummary!!.contains("本次最近一次拒绝：具体原因未确认。"))
            assertFalse(result.requestSummary.contains("NEW_INTERNAL_REASON"))
        }
    }

    @Test fun pendingCallbacksWithoutRejectionNeverInventRejectionOrGpsReceipt() {
        val result = presentNavigationLocation(MapScreenState(locating = true, locationDiagnostics =
            MapLocationDiagnostics(9L, observedCallbacks = 3L, unknown = 3L,
                lastRejectionReason = "GPS_REPORTED_ACCURACY_TOO_WIDE")), 0L)
        assertEquals("正在等待位置", result.title)
        assertTrue(result.requestSummary!!.contains("待确认或未知3"))
        assertFalse(result.requestSummary.contains("最近一次拒绝"))
        assertFalse(result.requestSummary.contains("20米"))
    }

    @Test fun acceptedRequestCanRetainEarlierRejectionWithoutDowngradingCurrentState() {
        val result = presentNavigationLocation(gps().copy(locationDiagnostics =
            MapLocationDiagnostics(10L, observedCallbacks = 3L, accepted = 1L, rejected = 1L,
                unknown = 1L, lastRejectionReason = "GPS_OUT_OF_ORDER")), 2_000_000_000L)
        assertEquals("已收到GPS位置", result.title)
        assertTrue(result.requestSummary!!.contains("最近一次拒绝"))
        assertTrue(result.detail.contains("实际精度未验证"))
    }
}
