package com.example.shanji.dev.ui

import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.navigation.*
import org.junit.Assert.*
import org.junit.Test

class RouteFollowingPresentationTest {
    private val fix = NavigationFix(Wgs84Coordinate(30.0, 120.0), 1L, 2L,
        NavigationFixSource.SYSTEM_GPS, 1L, reportedAccuracyMeters = 8f, algorithmVersion = "test")
    private fun match(status: RouteFollowingStatus = RouteFollowingStatus.MATCHED) = RouteFollowingResult(
        fix, status, progressMeters = 80.0, remainingMeters = 120.0, crossTrackMeters = 5.0,
        reason = "test", matchedSegmentIndex = 0, matchedEdgeIndex = 0)

    @Test fun matchedProgressIsSegmentReferenceNotActualWalkedDistance() {
        val result = match()
        val text = presentRouteFollowing(result, RouteDirection.FORWARD)
        assertEquals("已匹配参考路段", text.title)
        assertTrue(text.detail.contains("实际精度未验证"))
        assertTrue(text.progress!!.contains("第1段"))
        assertTrue(text.progress!!.contains("沿程不等于实际已走距离"))
        assertSame(fix, result.fix)
        assertEquals(Wgs84Coordinate(30.0, 120.0), fix.coordinateWgs84)
    }
    @Test fun reverseDirectionIsExplicitUserPlan() {
        val text = presentRouteFollowing(match().copy(remainingMeters = 80.0), RouteDirection.REVERSE)
        assertTrue(text.progress!!.contains("逆向参考路线"))
        assertTrue(text.progress!!.contains("目标约80米"))
    }
    @Test fun ambiguousAndInsufficientQualityNeverDisplayFineProgress() {
        for (status in listOf(RouteFollowingStatus.AMBIGUOUS, RouteFollowingStatus.QUALITY_INSUFFICIENT,
            RouteFollowingStatus.WAITING, RouteFollowingStatus.STALE, RouteFollowingStatus.UNAVAILABLE)) {
            assertNull(presentRouteFollowing(match(status), RouteDirection.FORWARD).progress)
        }
        assertNull(presentRouteFollowing(match().copy(ambiguity = true), RouteDirection.FORWARD).progress)
    }
    @Test fun offRouteIsSuspectedAndDoesNotClaimGpsTruth() {
        val text = presentRouteFollowing(match(RouteFollowingStatus.OFF_ROUTE), RouteDirection.FORWARD)
        assertEquals("疑似偏离参考路线", text.title)
        assertTrue(text.detail.contains("定位误差也可能"))
        assertNull(text.progress)
    }
    @Test fun unknownOrNonFiniteRemainingHasNoPreciseProgress() {
        assertNull(presentRouteFollowing(match().copy(remainingMeters = null), RouteDirection.UNKNOWN).progress)
        assertNull(presentRouteFollowing(match().copy(progressMeters = Double.NaN), RouteDirection.FORWARD).progress)
    }
    @Test fun initialPresentationExplainsForegroundScope() {
        val text = presentRouteFollowing(null, RouteDirection.FORWARD)
        assertTrue(text.detail.contains("离开页面即停止"))
        assertNull(text.progress)
        assertEquals("等待路线位置", presentRouteFollowing(null, RouteDirection.FORWARD, enabled = true).title)
    }
    @Test fun followingPositionMessageMatchesPeriodicUpdates() {
        val state = MapScreenState(routeFollowingEnabled = true,
            navigationSnapshot = NavigationSnapshot(fix, NavigationStatus.UNCERTAIN, "test"))
        val text = presentNavigationLocation(state, 3L)
        assertTrue(text.detail.contains("当前地图页面跟随"))
        assertFalse(text.detail.contains("本次为一次定位"))
    }
}
