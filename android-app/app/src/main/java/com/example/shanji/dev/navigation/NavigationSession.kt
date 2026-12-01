package com.example.shanji.dev.navigation

import android.location.LocationManager
import android.os.Handler
import android.os.SystemClock
import com.example.shanji.dev.ui.RouteFollowingAlertGate
import com.example.shanji.dev.ui.map.MapLocationSource
import com.example.shanji.dev.ui.map.MapLocationResult

/** One main-thread session. It owns registrations/timers, never recording or persistence. */
internal class NavigationSession(
    private val plan: NavigationPlan,
    index: RouteFollowingIndex,
    private val source: MapLocationSource,
    private val handler: Handler,
    private val publish: (BackgroundNavigationState) -> Unit,
    private val alert: () -> Unit,
    private val ended: (String) -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val canContinue: () -> Boolean = { true },
) {
    private val engine = RouteFollowingEngine(index, preferredDirection = plan.direction)
    private val traversal = RouteTraversalTracker(index)
    private val alerts = RouteFollowingAlertGate()
    private var state = BackgroundNavigationState(plan.id, plan.activity.activity.id, true, plan.alerts, plan.direction)
    private var active = false
    private var generation = 0L
    private var inFlight = false
    private var deadline: Runnable? = null
    private var next: Runnable? = null
    private val watch = object : Runnable {
        override fun run() {
            if (!active) return
            if (!runCatching { canContinue() }.getOrDefault(false)) {
                ended("导航通知不可用，后台导航已停止；请回到前台检查后重新开始。")
                return
            }
            val access = runCatching { source.access() }.getOrNull()
            if (access == null || !access.precise || !access.enabled) {
                ended("定位权限或系统定位已关闭，后台导航已停止。")
                return
            }
            val fix = state.navigation.fix
            if (fix != null && clock() - fix.observedElapsedRealtimeNanos > 10_000_000_000L && state.navigation.status != NavigationStatus.STALE) {
                update(state.navigation.copy(status = NavigationStatus.STALE, reason = "OBSERVATION_EXPIRED"), "位置已过期，等待新的GPS；偏航判断暂停。")
            }
            handler.postDelayed(this, 1000)
        }
    }
    fun start() {
        check(!active)
        active = true
        alerts.update(plan.id, true, null, state.alerts)
        publish(state)
        handler.post(watch)
        request()
    }
    fun setAlerts(enabled: Boolean) { state = state.copy(alerts = enabled); publish(state) }
    fun close() {
        active = false; generation++; inFlight = false
        deadline?.let(handler::removeCallbacks); next?.let(handler::removeCallbacks)
        handler.removeCallbacks(watch); source.cancel()
        alerts.update(null, false, null, false)
    }
    private fun update(snapshot: NavigationSnapshot, message: String) {
        if (!active) return
        val result = engine.update(snapshot)
        state = state.copy(navigation = snapshot, result = result, traversal = traversal.update(result), message = message)
        if (alerts.update(plan.id, true, result, state.alerts)) alert()
        publish(state)
    }
    private fun request() {
        if (!active || inFlight) return
        val access = runCatching { source.access() }.getOrNull()
        if (access == null || !access.precise || !access.enabled) { ended("需要精确位置权限及系统定位，后台导航已停止。"); return }
        if (source.diagnostics?.gpsProviderEnabled == false) { unavailable("GPS暂不可用，等待恢复。"); return }
        val token = ++generation
        val started = clock()
        inFlight = true
        deadline = Runnable { if (active && token == generation && inFlight) finish(token, null, started, clock()) }
            .also { handler.postDelayed(it, 30_000) }
        try {
            source.request { result ->
                val received = clock()
                handler.post { finish(token, result, started, received) }
            }
        } catch (_: Exception) { finish(token, null, started, clock()) }
    }
    private fun finish(token: Long, result: MapLocationResult?, started: Long, received: Long) {
        if (!active || token != generation || !inFlight) return
        inFlight = false; generation++; source.cancel()
        deadline?.let(handler::removeCallbacks); deadline = null
        val now = clock()
        val found = result as? MapLocationResult.Found
        val observation = found?.observation
        val access = runCatching { source.access() }.getOrNull()
        if (access == null || !access.precise || !access.enabled) { ended("定位权限或开关已改变，后台导航已停止。"); return }
        val valid = found != null && observation != null && observation.provider == LocationManager.GPS_PROVIDER &&
            source.diagnostics?.gpsProviderEnabled != false && !found.fix.approximate && found.fix.accuracyM <= 20f &&
            observation.requestGeneration > 0 && found.observedAtElapsedRealtimeNanos >= started &&
            observation.receivedAtElapsedRealtimeNanos >= found.observedAtElapsedRealtimeNanos &&
            observation.receivedAtElapsedRealtimeNanos <= received && received >= started && received - started < 30_000_000_000L &&
            now >= received && now - found.observedAtElapsedRealtimeNanos <= 10_000_000_000L
        if (!valid) { unavailable("等待新的GPS位置；当前不判断偏航。"); return }
        val fix = NavigationFix(found!!.fix.coordinate, found.observedAtElapsedRealtimeNanos,
            observation!!.receivedAtElapsedRealtimeNanos, NavigationFixSource.SYSTEM_GPS, token,
            reportedAccuracyMeters = found.fix.accuracyM, algorithmVersion = "background-system-gps/1")
        update(NavigationSnapshot(fix, NavigationStatus.UNCERTAIN, "SYSTEM_GPS_UNCALIBRATED"), "后台导航运行中，位置与路线匹配仅供参考。")
        schedule()
    }
    private fun unavailable(message: String) {
        update(NavigationSnapshot(null, NavigationStatus.UNAVAILABLE, "WAITING_FOR_GPS"), message)
        schedule()
    }
    private fun schedule() {
        next?.let(handler::removeCallbacks)
        if (active) next = Runnable { next = null; request() }.also { handler.postDelayed(it, 5000) }
    }
}
