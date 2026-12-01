package com.example.shanji.dev.ui

import com.example.shanji.dev.navigation.*
import org.junit.Assert.*
import org.junit.Test

class RouteTraversalPresentationTest {
    @Test fun pendingEvidenceDoesNotClaimPoorGpsOrConfirmedDeviation() {
        val result = RouteFollowingResult(null, RouteFollowingStatus.QUALITY_INSUFFICIENT,
            crossTrackMeters = 40.0, reason = "OFF_ROUTE_PENDING", deviationThresholdMeters = 30.0,
            outsideObservationCount = 2)
        val text = presentRouteFollowing(result, RouteDirection.FORWARD)
        assertEquals("正在核对是否偏离", text.title)
        assertTrue(text.evidence!!.contains("约40米"))
        assertTrue(text.evidence!!.contains("门限约30米"))
        assertTrue(text.evidence!!.contains("2次"))
        assertNull(text.progress)
    }
    @Test fun absentAndNonFiniteEvidenceIsNeverInventedOrShownAsFresh() {
        val result = RouteFollowingResult(null, RouteFollowingStatus.QUALITY_INSUFFICIENT,
            crossTrackMeters = Double.NaN, reason = "quality", deviationThresholdMeters = Double.POSITIVE_INFINITY)
        assertNull(presentRouteFollowing(result, RouteDirection.FORWARD).evidence)
        assertNull(presentRouteFollowing(result.copy(status = RouteFollowingStatus.STALE,
            crossTrackMeters = 10.0, deviationThresholdMeters = 25.0), RouteDirection.FORWARD).evidence)
    }
    @Test fun confirmedCoverageIsEstimatedAndLimitedStateVisible() {
        val text = presentRouteTraversal(RouteTraversalSnapshot(confirmedMeters = 81.0, limited = true))
        assertTrue(text.contains("约81米"))
        assertTrue(text.contains("不是实际测绘距离或全程完成率"))
        assertTrue(text.contains("显示已达上限"))
        assertFalse(presentRouteTraversal(RouteTraversalSnapshot(confirmedMeters = Double.NaN)).contains("NaN"))
    }
    @Test fun thirtyMeterDistanceBelowDynamicThresholdIsStillVisibleWithoutFineProgress() {
        for (threshold in listOf(30.0, 45.0)) {
            val result = RouteFollowingResult(null, RouteFollowingStatus.MATCHED,
                crossTrackMeters = 30.0, reason = "GEOMETRIC_MATCH_UNCALIBRATED", deviationThresholdMeters = threshold,
                progressMeters = 50.0, remainingMeters = 50.0)
            val text = presentRouteFollowing(result, RouteDirection.FORWARD)
            assertEquals("距参考路线较远，尚未确认偏离", text.title)
            assertTrue(text.detail.contains("核对周围环境"))
            assertNull(text.progress)
        }
    }
    @Test fun traversalWaitingAndUnstablePositionsDoNotAssertNoActualWalking() {
        assertTrue(presentRouteTraversal(RouteTraversalSnapshot(reason = "WAITING_FOR_CONTINUOUS_PAIR"))
            .contains("不能据此判断实际没有行走"))
        assertTrue(presentRouteTraversal(RouteTraversalSnapshot(confirmedMeters = 15.0, reason = "QUALITY_INSUFFICIENT"))
            .contains("保留已确认路段"))
        assertTrue(presentRouteTraversal(RouteTraversalSnapshot(reason = "ANCHOR_INTERRUPTED"))
            .contains("不补绘缺测期间路线"))
    }

}
