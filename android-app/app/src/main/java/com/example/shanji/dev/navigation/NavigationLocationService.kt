package com.example.shanji.dev.navigation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.shanji.dev.data.SavedTrackLoadResult
import com.example.shanji.dev.ui.LocalImports
import com.example.shanji.dev.ui.RouteFollowingAlertPlayer
import com.example.shanji.dev.ui.map.MapLocationController
import com.example.shanji.dev.ui.map.MapLocationSource
import java.util.concurrent.Executors

/** Explicit, non-sticky navigation only. No route, positions or recovery commands are persisted. */
open class NavigationLocationService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    private var sessionId: String? = null
    private var generation = 0L
    private var session: NavigationSession? = null
    private var source: MapLocationSource? = null
    private lateinit var player: RouteFollowingAlertPlayer
    private var wake: PowerManager.WakeLock? = null
    private val renewWake = object : Runnable {
        override fun run() {
            if (sessionId == null) return
            runCatching { wake?.acquire(15 * 60_000L) }
            handler.postDelayed(this, 10 * 60_000L)
        }
    }
    override fun onCreate() {
        super.onCreate()
        player = RouteFollowingAlertPlayer(this)
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "路线跟随", NotificationManager.IMPORTANCE_LOW).apply {
                description = "后台导航状态和停止操作"; setSound(null, null); enableVibration(false)
            })
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requested = intent?.getStringExtra(NAV_SESSION)
        when (intent?.action) {
            NAV_START -> {
                val plan = BackgroundNavigation.take(requested)
                if (plan != null) start(plan) else if (sessionId == null) stopSelf()
            }
            NAV_STOP -> if (requested != null && requested == sessionId) finish("后台导航已停止。") else if (sessionId == null) stopSelf()
            NAV_MUTE -> if (requested != null && requested == sessionId) {
                val enabled = !BackgroundNavigation.state.alerts
                if (session != null) session?.setAlerts(enabled) else {
                    BackgroundNavigation.state = BackgroundNavigation.state.copy(alerts = enabled)
                    runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(BackgroundNavigation.state)) }
                }
            } else if (sessionId == null) stopSelf()
            else -> if (sessionId == null) stopSelf()
        }
        return START_NOT_STICKY
    }
    private fun start(plan: NavigationPlan) {
        clearResources()
        sessionId = plan.id
        val token = ++generation
        val initial = BackgroundNavigationState(plan.id, plan.activity.activity.id, true, plan.alerts, plan.direction,
            message = "正在核对参考路线…")
        BackgroundNavigation.state = initial
        try {
            val location = createLocationSource()
            source = location
            val access = location.access()
            if (!access.precise || !access.enabled || !navigationNotificationsAllowed(this)) {
                finish("后台导航需要精确位置、系统定位和通知权限，请在前台检查后重试。"); return
            }
            if (Build.VERSION.SDK_INT >= 26 && getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
                finish("路线跟随通知已关闭，请启用后重新开始。"); return
            }
            if (Build.VERSION.SDK_INT >= 29) ServiceCompat.startForeground(this, NOTIFICATION, notification(initial), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(NOTIFICATION, notification(initial))
            wake = (getSystemService(POWER_SERVICE) as? PowerManager)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shanji:navigation")?.apply {
                setReferenceCounted(false)
            }
            renewWake.run()
            loader.execute {
                val index = runCatching { readReference(plan) }
                handler.post {
                    if (token != generation || sessionId != plan.id) return@post
                    index.onSuccess { reference ->
                        val running = NavigationSession(plan.copy(alerts = BackgroundNavigation.state.alerts), reference, location, handler,
                            publish = { state ->
                                if (sessionId == state.sessionId) {
                                    BackgroundNavigation.state = state
                                    if (!state.alerts || state.result?.status != RouteFollowingStatus.OFF_ROUTE) player.cancel()
                                    runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state)) }
                                }
                            }, alert = player::play, ended = ::finish,
                            canContinue = { navigationNotificationsAllowed(this) && (Build.VERSION.SDK_INT < 26 ||
                                getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE) })
                        session = running
                        running.start()
                    }.onFailure { finish("参考路线已变化、不可用或超出支持范围，后台导航未继续。原档案保留。") }
                }
            }
        } catch (_: Exception) { finish("后台导航启动失败，请回到前台检查权限和通知后重试。") }
    }
    internal open fun createLocationSource(): MapLocationSource = MapLocationController(this)
    internal open fun readReference(plan: NavigationPlan): RouteFollowingIndex {
        val loaded = LocalImports.get(application).loadTrack(plan.activity) as? SavedTrackLoadResult.Loaded
            ?: error("REFERENCE_UNAVAILABLE")
        val track = savedRouteReference(plan.activity, loaded) ?: error("REFERENCE_NOT_ELIGIBLE")
        return RouteFollowingIndex.fromTrack(track).also { check(it.unsupportedReason == null) }
    }
    private fun clearResources() {
        generation++
        session?.close(); session = null
        source?.cancel(); source = null
        if (::player.isInitialized) player.cancel()
        handler.removeCallbacks(renewWake)
        runCatching { if (wake?.isHeld == true) wake?.release() }; wake = null
    }
    private fun finish(message: String) {
        val id = sessionId
        clearResources(); sessionId = null
        if (id != null && BackgroundNavigation.state.sessionId == id) BackgroundNavigation.state =
            BackgroundNavigation.state.copy(active = false, navigation = NavigationSnapshot(null, NavigationStatus.UNAVAILABLE, "NAVIGATION_STOPPED"),
                result = null, message = message)
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    override fun onDestroy() {
        val id = sessionId
        clearResources(); sessionId = null; loader.shutdownNow()
        if (id != null && BackgroundNavigation.state.sessionId == id && BackgroundNavigation.state.active) {
            BackgroundNavigation.state = BackgroundNavigation.state.copy(active = false,
                navigation = NavigationSnapshot(null, NavigationStatus.UNAVAILABLE, "SERVICE_DESTROYED"), result = null,
                message = "后台导航已结束；如需继续，请在地图页明确重新开始。")
        }
        super.onDestroy()
    }
    private fun notification(state: BackgroundNavigationState): Notification {
        val open = PendingIntent.getActivity(this, 8301, navigationOpenIntent(this), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        fun action(command: String) = PendingIntent.getService(this, command.hashCode(), Intent(this, NavigationLocationService::class.java)
            .setAction(command).setData(android.net.Uri.parse("shanji://navigation/${state.sessionId}/$command"))
            .putExtra(NAV_SESSION, state.sessionId), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = when (state.result?.status) {
            RouteFollowingStatus.OFF_ROUTE -> "疑似偏离参考路线，请核对周围环境"
            RouteFollowingStatus.MATCHED -> "正在跟随参考路线"
            else -> "等待新鲜GPS，暂不判断偏航"
        }
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("山迹 · 后台导航").setContentText(text).setContentIntent(open)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .addAction(0, if (state.alerts) "关闭偏离声振" else "开启偏离声振", action(NAV_MUTE))
            .addAction(0, "停止导航", action(NAV_STOP)).build()
    }
    companion object {
        internal const val CHANNEL = "shanji_navigation"
        internal const val NOTIFICATION = 8300
    }
}
