package com.example.shanji.dev.navigation

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.shanji.dev.MainActivity
import com.example.shanji.dev.data.SavedActivity
import java.util.UUID

internal const val ACTION_OPEN_NAVIGATION = "com.example.shanji.dev.OPEN_NAVIGATION"
internal const val NAV_START = "com.example.shanji.dev.NAV_START"
internal const val NAV_STOP = "com.example.shanji.dev.NAV_STOP"
internal const val NAV_MUTE = "com.example.shanji.dev.NAV_MUTE"
internal const val NAV_SESSION = "navigationSession"

internal data class NavigationPlan(val id: String, val activity: SavedActivity,
    val direction: RouteDirection, val alerts: Boolean)

internal data class BackgroundNavigationState(
    val sessionId: String? = null, val activityId: String? = null,
    val active: Boolean = false, val alerts: Boolean = true,
    val direction: RouteDirection = RouteDirection.FORWARD,
    val navigation: NavigationSnapshot = NavigationSnapshot(null, NavigationStatus.WAITING, "NO_OBSERVATION"),
    val result: RouteFollowingResult? = null, val traversal: RouteTraversalSnapshot = RouteTraversalSnapshot(),
    val message: String = "后台导航未启动。",
)

/** Process-local handoff only. A null restart intent can never resurrect GPS or a saved route. */
internal object BackgroundNavigation {
    var state by mutableStateOf(BackgroundNavigationState())
        internal set
    private var pending: NavigationPlan? = null
    @Synchronized fun offer(plan: NavigationPlan) { pending = plan }
    @Synchronized fun take(id: String?): NavigationPlan? {
        val plan = pending?.takeIf { it.id == id } ?: return null
        pending = null
        return plan
    }
    @Synchronized fun discard(id: String) { if (pending?.id == id) pending = null }
}

internal fun navigationNotificationsAllowed(context: Context): Boolean =
    (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        NotificationManagerCompat.from(context).areNotificationsEnabled()

internal fun navigationOpenIntent(context: Context): Intent = Intent(context, MainActivity::class.java)
    .setAction(ACTION_OPEN_NAVIGATION).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

internal object BackgroundNavigationClient {
    /** Called only by an explicit button while the map's Activity is resumed. */
    fun start(context: Context, activity: SavedActivity, direction: RouteDirection, alerts: Boolean): String? {
        if (BackgroundNavigation.state.active) return "已有后台导航，请先停止再更换路线。"
        if (!navigationNotificationsAllowed(context)) return "后台导航需要开启通知，以便查看状态和停止导航。"
        val plan = NavigationPlan(UUID.randomUUID().toString(), activity, direction, alerts)
        BackgroundNavigation.offer(plan)
        BackgroundNavigation.state = BackgroundNavigationState(plan.id, activity.activity.id, true, alerts, direction,
            message = "正在启动后台导航并核对参考路线…")
        return try {
            ContextCompat.startForegroundService(context, Intent(context, NavigationLocationService::class.java)
                .setAction(NAV_START).putExtra(NAV_SESSION, plan.id))
            Handler(Looper.getMainLooper()).postDelayed({
                // If the service never claims the launch, don't leave an eternal "starting" UI.
                if (BackgroundNavigation.take(plan.id) != null && BackgroundNavigation.state.sessionId == plan.id) {
                    BackgroundNavigation.state = BackgroundNavigation.state.copy(active = false,
                        message = "后台导航未确认启动，请保持应用前台并重新开始。")
                }
            }, 15_000)
            null
        } catch (_: Exception) {
            BackgroundNavigation.discard(plan.id)
            if (BackgroundNavigation.state.sessionId == plan.id) BackgroundNavigation.state =
                BackgroundNavigation.state.copy(active = false, message = "后台导航未能启动。")
            "后台导航未能启动，请保持应用前台并检查定位及通知权限后重试。"
        }
    }
    fun command(context: Context, action: String) {
        val state = BackgroundNavigation.state
        if (!state.active || action !in setOf(NAV_STOP, NAV_MUTE)) return
        // Stop can arrive before Android delivers NAV_START. Consume that handoff now,
        // so a delayed start intent cannot register GPS after the user cancelled it.
        if (action == NAV_STOP && BackgroundNavigation.take(state.sessionId) != null) {
            BackgroundNavigation.state = state.copy(active = false,
                navigation = NavigationSnapshot(null, NavigationStatus.UNAVAILABLE, "NAVIGATION_STOPPED"),
                result = null, message = "后台导航已停止。")
            return
        }
        runCatching { context.startService(Intent(context, NavigationLocationService::class.java)
            .setAction(action).putExtra(NAV_SESSION, state.sessionId)) }
    }
}
