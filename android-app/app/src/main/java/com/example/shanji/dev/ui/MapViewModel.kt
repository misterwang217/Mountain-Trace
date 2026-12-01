package com.example.shanji.dev.ui

import android.app.Application
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.example.shanji.dev.navigation.NavigationFix
import com.example.shanji.dev.navigation.NavigationFixSource
import com.example.shanji.dev.navigation.NavigationPositionSource
import com.example.shanji.dev.navigation.NavigationSnapshot
import com.example.shanji.dev.navigation.NavigationStatus
import com.example.shanji.dev.navigation.RouteDirection
import com.example.shanji.dev.navigation.RouteFollowingEngine
import com.example.shanji.dev.navigation.RouteTraversalSnapshot
import com.example.shanji.dev.navigation.RouteTraversalTracker
import com.example.shanji.dev.navigation.ahead
import com.example.shanji.dev.navigation.RouteFollowingIndex
import com.example.shanji.dev.navigation.RouteFollowingResult
import com.example.shanji.dev.navigation.savedRouteReference
import com.example.shanji.dev.data.MapConsentRepository
import com.example.shanji.dev.data.SavedActivity
import com.example.shanji.dev.data.SavedTrackLoadResult
import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.domain.track.MapDisplayTrackBuilder
import com.example.shanji.dev.domain.track.TrackOutline
import com.example.shanji.dev.domain.track.TrackOutlineBuilder
import com.example.shanji.dev.ui.map.AMapConfiguration
import com.example.shanji.dev.ui.map.MapLocationAccess
import com.example.shanji.dev.ui.map.MapLocationController
import com.example.shanji.dev.ui.map.MapLocationDiagnostics
import com.example.shanji.dev.ui.map.MapLocationFix
import com.example.shanji.dev.ui.map.MapLocationResult
import com.example.shanji.dev.ui.map.MapLocationSource
import com.example.shanji.dev.ui.map.MAP_LOCATION_MAX_AGE_NANOS
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class MapScreenState(
    val localNavigationMode: Boolean = false,
    val hasKey: Boolean = false,
    val consentAccepted: Boolean = false,
    val consentDeferred: Boolean = false,
    val mapReady: Boolean = false,
    val mapInitializing: Boolean = false,
    val sdkError: Boolean = false,
    val selectedActivityId: String? = null,
    val loadingTrack: Boolean = false,
    val displayTrack: MapDisplayTrack? = null,
    val trackOutline: TrackOutline? = null,
    val trackError: String? = null,
    val surfaceReady: Boolean = false,
    val locating: Boolean = false,
    val awaitingLocationPermission: Boolean = false,
    val navigationSnapshot: NavigationSnapshot = NavigationSnapshot(null, NavigationStatus.WAITING, "NO_OBSERVATION"),
    val displayOnlyLocationFix: MapLocationFix? = null,
    val locationApproximate: Boolean = false,
    val locationDiagnostics: MapLocationDiagnostics? = null,
    val publishedAtElapsedNanos: Long? = null,
    val locationRequestId: Long = 0,
    val routeCameraRequestId: Long = 0,
    val routeFollowingEnabled: Boolean = false,
    val routeFollowingDirection: RouteDirection = RouteDirection.FORWARD,
    val routeFollowingSnapshot: RouteFollowingResult? = null,
    val routeTraversal: RouteTraversalSnapshot = RouteTraversalSnapshot(),
    val routeFollowingSessionId: Long = 0,
    val routeAvailable: Boolean = false,
    val locationMessage: String? = null,
) {
    /** GPS coordinates have one owner; other sources remain display-only. */
    val locationFix: MapLocationFix? get() = navigationSnapshot.fix?.let { fix ->
        fix.reportedAccuracyMeters?.let { MapLocationFix(fix.coordinateWgs84, it, locationApproximate) }
    } ?: displayOnlyLocationFix
}

private fun unavailableNavigation(reason: String) = NavigationSnapshot(null, NavigationStatus.UNAVAILABLE, reason)

internal enum class MapAccessMode { KEY_MISSING, CONSENT_REQUIRED, INITIALIZING, SDK_ERROR, READY }

internal fun canInitializeMapSdk(state: MapScreenState): Boolean = !state.localNavigationMode && state.hasKey && state.consentAccepted

internal fun mapAccessMode(state: MapScreenState): MapAccessMode = when {
    !state.hasKey -> MapAccessMode.KEY_MISSING
    !state.consentAccepted -> MapAccessMode.CONSENT_REQUIRED
    state.sdkError -> MapAccessMode.SDK_ERROR
    state.mapReady -> MapAccessMode.READY
    else -> MapAccessMode.INITIALIZING
}

internal fun acceptMapConsentState(state: MapScreenState): MapScreenState =
    state.copy(consentAccepted = true, consentDeferred = false, sdkError = false)

internal fun withdrawMapConsentState(state: MapScreenState): MapScreenState = state.copy(
    consentAccepted = false,
    consentDeferred = false,
    mapReady = false,
    mapInitializing = false,
    sdkError = false,
    selectedActivityId = null,
    loadingTrack = false,
    displayTrack = null,
    trackOutline = null,
    trackError = null,
    routeFollowingEnabled = false,
    routeFollowingSnapshot = null,
    routeTraversal = RouteTraversalSnapshot(),
    routeAvailable = false,
)

internal fun applyMapTrackLoadResult(
    state: MapScreenState,
    requestIsCurrent: Boolean,
    result: Result<MapDisplayTrack?>,
    outline: TrackOutline? = null,
): MapScreenState = if (!requestIsCurrent) state else state.copy(
    loadingTrack = false,
    displayTrack = result.getOrNull(),
    trackOutline = if (result.isSuccess) outline else null,
    trackError = if (result.isFailure) MAP_TRACK_FAILURE_MESSAGE else null,
)

internal const val MAP_TRACK_FAILURE_MESSAGE = "无法读取这条活动轨迹；活动记录仍保留。请重新选择活动后重试。"

/** Uses the recording reader's exact confirmed checkpoint, never a pending location callback. */
internal fun mapStateForCurrentRecording(base: MapScreenState, recording: RecordUiState): MapScreenState {
    val cleared = base.copy(selectedActivityId = null, loadingTrack = false,
        displayTrack = null, trackOutline = null, trackError = null, routeTraversal = RouteTraversalSnapshot())
    if (!shouldShowSavedTrackSketch(recording)) {
        return cleared.copy(trackError = "当前没有未完成记录。请从已保存活动选择路线。")
    }
    val checkpoint = recording.checkpoint
    val sketch = recording.savedTrackSketch
    val matches = checkpoint != null && savedSketchMatchesCheckpoint(sketch,
        recording.activeSessionId!!, checkpoint.durableSequence, checkpoint.savedPointCount)
    val presentation = presentSavedTrackSketch(sketch, matches, checkpoint?.savedPointCount ?: 0)
    return when (presentation.display) {
        SavedTrackSketchDisplay.EMPTY -> cleared
        SavedTrackSketchDisplay.LOADING -> cleared.copy(loadingTrack = true)
        SavedTrackSketchDisplay.UNAVAILABLE -> cleared.copy(trackError = presentation.message)
        SavedTrackSketchDisplay.AVAILABLE -> cleared.copy(
            displayTrack = sketch?.displayTrack, trackOutline = sketch?.outline,
        )
    }
}

/** Invalidates earlier track reads as soon as the selection changes. */
internal class MapTrackLoadGate {
    private val generation = AtomicLong(0)

    fun begin(): Long = generation.incrementAndGet()
    fun isCurrent(token: Long): Boolean = generation.get() == token
}

class MapViewModel internal constructor(application: Application, private val locations: MapLocationSource,
    initialState: MapScreenState,
    private val trackReader: ((SavedActivity) -> SavedTrackLoadResult)? = null,
    private val initializeMapSdk: (Application) -> Unit = { AMapConfiguration.initializeAfterConsent(it) },
) : AndroidViewModel(application), NavigationPositionSource {
    constructor(application: Application) : this(application, MapLocationController(application), readInitialState(application))
    var state by mutableStateOf(initialState)
        private set

    override val navigationSnapshot: NavigationSnapshot get() = runCatching {
        if (closed.get()) return unavailableNavigation("VIEWMODEL_CLOSED")
        val snapshot = state.navigationSnapshot
        val access = if (snapshot.fix != null) locations.access() else null
        if (access != null && (!access.precise || !access.enabled)) unavailableNavigation("LOCATION_ACCESS_CHANGED")
        else if (snapshot.fix != null && locations.diagnostics?.gpsProviderEnabled == false) unavailableNavigation("GPS_DISABLED")
        else snapshot.expireAt(SystemClock.elapsedRealtimeNanos(), MAP_LOCATION_MAX_AGE_NANOS)
    }.getOrElse { unavailableNavigation("INVALID_MONOTONIC_TIME") }

    private val consentRepository = MapConsentRepository(application)
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val trackLoads = LatestTaskRunner(executor)
    private val trackLoadGate = MapTrackLoadGate()
    private val closed = AtomicBoolean(false)

    private var initializationRequested = false
    private var pageVisible = false
    private var foreground = false
    private var locationGeneration = 0L
    private var cameraGeneration = 0L
    private var permissionCompletionPending = false
    private var locationExpiry: Runnable? = null
    private var locationRequestWatch: Runnable? = null
    private var locationDiagnosticsBound = false
    fun routeAhead(result: RouteFollowingResult?, direction: RouteDirection, now: Long) =
        routeIndex?.ahead(result, direction, now)

    private var routeIndex: RouteFollowingIndex? = null
    private var routeEngine: RouteFollowingEngine? = null
    private var traversalTracker: RouteTraversalTracker? = null
    private var followingEpoch = 0L
    private var followingNext: Runnable? = null

    fun onMapForeground(resumed: Boolean) {
        if (closed.get()) return
        foreground = resumed
        if (!resumed) {
            if (state.awaitingLocationPermission || permissionCompletionPending) {
                clearLocationExpiry()
                locationGeneration++
                locations.cancel()
                state = state.copy(locating = false, navigationSnapshot = unavailableNavigation("NAVIGATION_CLEARED"), displayOnlyLocationFix = null, publishedAtElapsedNanos = null,
                    locationDiagnostics = null)
            } else cancelLocation(clearFix = true)
        } else if (permissionCompletionPending) {
            permissionCompletionPending = false
            if (canLocate()) startLocation(locations.access())
        }
    }

    fun onMapHidden() {
        if (closed.get()) return
        pageVisible = false
        foreground = false
        cancelLocation(clearFix = true)
        state = state.copy(surfaceReady = false)
    }

    fun onSurfaceReady() {
        if (closed.get() || !pageVisible || !canInitializeMapSdk(state)) return
        state = state.copy(surfaceReady = true)
    }

    fun onSurfaceHidden() {
        if (closed.get()) return
        if (!state.localNavigationMode) cancelLocation(clearFix = true)
        state = state.copy(surfaceReady = false)
    }

    private fun canLocate() = !closed.get() && pageVisible && foreground &&
        (state.localNavigationMode || (mapAccessMode(state) == MapAccessMode.READY && state.surfaceReady))

    /** Switching the display never carries an old location request or following session across modes. */
    fun setLocalNavigationMode(enabled: Boolean) {
        if (closed.get() || state.localNavigationMode == enabled) return
        cancelLocation(clearFix = true)
        state = state.copy(localNavigationMode = enabled, surfaceReady = false)
        if (!enabled && pageVisible && canInitializeMapSdk(state) && !state.mapReady) initializeAfterConsent()
    }

    /** Returns true only when this explicit click needs the Activity permission launcher. */
    fun requestCurrentLocation(): Boolean {
        if (state.routeFollowingEnabled) stopRouteFollowing()
        if (!canLocate() || state.locating || state.awaitingLocationPermission) return false
        clearLocationExpiry()
        val access = locations.access()
        if (!access.granted) {
            locationDiagnosticsBound = false
            state = state.copy(awaitingLocationPermission = true, navigationSnapshot = unavailableNavigation("PERMISSION_REQUIRED"), displayOnlyLocationFix = null,
                locationDiagnostics = null, publishedAtElapsedNanos = null,
                locationMessage = "需要位置权限；可允许大致位置。")
            return true
        }
        startLocation(access)
        return false
    }

    fun onLocationPermissionResult() {
        if (closed.get() || !state.awaitingLocationPermission) return
        state = state.copy(awaitingLocationPermission = false)
        if (pageVisible && !foreground) {
            // A system permission dialog may pause this Activity. Continue the original
            // explicit request only after its result and a resumed visible page coincide.
            permissionCompletionPending = true
            return
        }
        if (!canLocate()) return
        startLocation(locations.access())
    }

    private fun startLocation(access: MapLocationAccess, moveCamera: Boolean = true) {
        if (state.routeFollowingEnabled) clearLocationRequestWatch() else clearLocationExpiry()
        if (state.routeFollowingEnabled && (!access.precise || !access.enabled || locations.diagnostics?.gpsProviderEnabled == false)) {
            cancelLocation(clearFix = true)
            state = state.copy(locationMessage = "路线跟随需要精确位置与GPS；请在系统位置设置中开启后重新开始。")
            return
        }
        if (!access.granted || !access.enabled) {
            locationDiagnosticsBound = false
            state = state.copy(navigationSnapshot = unavailableNavigation("LOCATION_ACCESS_CHANGED"), displayOnlyLocationFix = null,
                locationDiagnostics = null, publishedAtElapsedNanos = null, locationMessage = if (!access.granted)
                "未允许位置访问；可再次点击定位授权，或在系统设置中开启。" else "请先打开系统定位，再重试。")
            return
        }
        val token = ++locationGeneration
        locationDiagnosticsBound = true
        val startedAt = SystemClock.elapsedRealtimeNanos()
        state = state.copy(locating = true,
            navigationSnapshot = if (state.routeFollowingEnabled && state.navigationSnapshot.fix != null) state.navigationSnapshot
                else NavigationSnapshot(null, NavigationStatus.WAITING, "REQUEST_PENDING"),
            displayOnlyLocationFix = null, locationDiagnostics = null,
            publishedAtElapsedNanos = if (state.routeFollowingEnabled) state.publishedAtElapsedNanos else null, locationMessage =
            if (state.routeFollowingEnabled) "正在前台跟随参考路线；定位与路线匹配仅供参考。"
            else if (access.precise) "正在等待当前位置，最长30秒…" else "正在等待大致位置，最长30秒；不代表精确定位。")
        scheduleRequestWatch(token, startedAt, access.precise)
        locations.request { result ->
            // A valid fix at controller completion can become stale while queued for the UI.
            val callbackReceivedAtNanos = SystemClock.elapsedRealtimeNanos()
            if (token == locationGeneration && state.locating) clearLocationRequestWatch()
            main.post {
                if (token != locationGeneration || !state.locating || !canLocate()) return@post
                val latest = locations.access()
                if (!latest.granted || access.precise && !latest.precise || !latest.enabled) {
                    cancelLocation(clearFix = true)
                    state = state.copy(navigationSnapshot = unavailableNavigation("LOCATION_ACCESS_CHANGED"),
                        locationDiagnostics = finalLocationDiagnostics(publicationRejected = result is MapLocationResult.Found &&
                            result.observation?.provider == LocationManager.GPS_PROVIDER),
                        locationMessage = "位置权限或系统定位已改变，请重新定位。")
                    return@post
                }
                clearLocationRequestWatch()
                locations.cancel()
                locationGeneration++
                val nowNanos = SystemClock.elapsedRealtimeNanos()
                val queuedForNanos = nowNanos - callbackReceivedAtNanos
                val displayResult = if (result is MapLocationResult.Found &&
                    result.observation?.provider == LocationManager.GPS_PROVIDER &&
                    (callbackReceivedAtNanos < startedAt || callbackReceivedAtNanos - startedAt >= 30_000_000_000L)) {
                    MapLocationResult.Failed("30秒定位请求已结束，请重新定位。")
                } else if (result is MapLocationResult.Found &&
                    (queuedForNanos < 0L || queuedForNanos > MAP_LOCATION_MAX_AGE_NANOS ||
                        result.observedAtElapsedRealtimeNanos < 0L ||
                        result.observedAtElapsedRealtimeNanos > callbackReceivedAtNanos ||
                        nowNanos < result.observedAtElapsedRealtimeNanos ||
                        nowNanos - result.observedAtElapsedRealtimeNanos > MAP_LOCATION_MAX_AGE_NANOS)) {
                    MapLocationResult.Failed("定位结果到达页面时已过期，请重新定位。")
                } else if (state.routeFollowingEnabled && result is MapLocationResult.Found &&
                    result.observation?.provider != LocationManager.GPS_PROVIDER) {
                    MapLocationResult.Failed("路线跟随需要新的GPS位置；网络或来源未确认位置不能用于跟随。")
                } else if (state.routeFollowingEnabled && result is MapLocationResult.Found &&
                    result.observedAtElapsedRealtimeNanos < startedAt) {
                    MapLocationResult.Failed("路线跟随未取得本次请求开始后的新GPS位置，请重新开始。")
                } else if (result is MapLocationResult.Found && !validNavigationMetadata(result, callbackReceivedAtNanos, access.precise && latest.precise)) {
                    MapLocationResult.Failed("定位来源或时间信息无效，请重新定位。")
                } else result
                val completionDiagnostics = finalLocationDiagnostics(
                    publicationRejected = result is MapLocationResult.Found &&
                        result.observation?.provider == LocationManager.GPS_PROVIDER &&
                        displayResult is MapLocationResult.Failed)
                state = when (displayResult) {
                    is MapLocationResult.Found -> state.copy(locating = false,
                        navigationSnapshot = navigationForResult(displayResult, token),
                        locationDiagnostics = completionDiagnostics, publishedAtElapsedNanos = nowNanos,
                        locationApproximate = displayResult.fix.approximate,
                        displayOnlyLocationFix = displayResult.fix.takeUnless {
                            displayResult.observation?.provider == LocationManager.GPS_PROVIDER
                        },
                        locationRequestId = if (moveCamera) ++cameraGeneration else state.locationRequestId, locationMessage = (if (displayResult.fix.approximate) "本次大致位置；" else "") + (when (displayResult.observation?.provider) { LocationManager.NETWORK_PROVIDER -> "本次网络位置，仅供地图参考，不作为GPS导航位置"; LocationManager.GPS_PROVIDER -> "本次GPS定位位置"; else -> "位置来源未确认，仅供地图参考" }) +
                            "；报告精度约${displayResult.fix.accuracyM.toInt()}米。半透明圈为精度估计，不保证实际位置在圈内。一次定位，非持续更新；位置超过30秒后清除标记。")
                    is MapLocationResult.Failed -> state.copy(locating = false,
                        navigationSnapshot = unavailableNavigation(if (nowNanos >= startedAt && nowNanos - startedAt >= 30_000_000_000L) "REQUEST_TIMEOUT" else "LOCATION_FAILED"), displayOnlyLocationFix = null,
                        locationDiagnostics = completionDiagnostics, publishedAtElapsedNanos = null,
                        locationMessage = displayResult.message)
                }
                if (displayResult is MapLocationResult.Found) {
                    scheduleLocationExpiry(state.locationRequestId, displayResult.observedAtElapsedRealtimeNanos, access.precise)
                    if (state.routeFollowingEnabled) {
                        updateRouteFollowing()
                        state = state.copy(locationMessage = "正在前台跟随参考路线；定位与路线匹配仅供参考。")
                        scheduleFollowingNext()
                    }
                } else if (state.routeFollowingEnabled) stopFollowingInternal()
            }
        }
    }

    /** Metadata is untrusted even when a test/alternative source supplies Found directly. */
    private fun validNavigationMetadata(result: MapLocationResult.Found, callbackAt: Long, preciseEligible: Boolean): Boolean {
        val observation = result.observation ?: return true // Legacy display-only; never invent GPS provenance.
        if (observation.provider != LocationManager.GPS_PROVIDER && observation.provider != LocationManager.NETWORK_PROVIDER) return false
        if (observation.provider == LocationManager.GPS_PROVIDER && (!preciseEligible || result.fix.approximate || locations.diagnostics?.gpsProviderEnabled == false)) return false
        if (observation.requestGeneration <= 0L ||
            observation.receivedAtElapsedRealtimeNanos < result.observedAtElapsedRealtimeNanos ||
            observation.receivedAtElapsedRealtimeNanos > callbackAt) return false
        fun validMotion(value: Double?, upperExclusive: Double? = null): Boolean = value == null ||
            (value.isFinite() && value >= 0.0 && value.toFloat().isFinite() &&
                (upperExclusive == null || value < upperExclusive && value.toFloat() < upperExclusive.toFloat()))
        return validMotion(observation.speedMetersPerSecond) && validMotion(observation.bearingDegrees, 360.0)
    }

    private fun navigationForResult(result: MapLocationResult.Found, vmGeneration: Long): NavigationSnapshot {
        val observation = result.observation
        if (observation == null || observation.provider != LocationManager.GPS_PROVIDER) {
            return unavailableNavigation("DISPLAY_ONLY_SOURCE")
        }
        return NavigationSnapshot(NavigationFix(
            coordinateWgs84 = result.fix.coordinate,
            observedElapsedRealtimeNanos = result.observedAtElapsedRealtimeNanos,
            receivedElapsedRealtimeNanos = observation.receivedAtElapsedRealtimeNanos,
            source = NavigationFixSource.SYSTEM_GPS,
            generation = vmGeneration,
            sessionId = null,
            reportedAccuracyMeters = result.fix.accuracyM,
            speedMetersPerSecond = observation.speedMetersPerSecond?.toFloat(),
            bearingDegrees = observation.bearingDegrees?.toFloat(),
            algorithmVersion = "system-gps-map/1",
            observationId = null,
        ), NavigationStatus.UNCERTAIN, "SYSTEM_GPS_UNCALIBRATED")
    }

    fun cancelCurrentLocation() {
        if (closed.get()) return
        cancelLocation(clearFix = true)
        state = state.copy(navigationSnapshot = unavailableNavigation("CANCELLED"), locationMessage = "已取消定位。")
    }

    private fun cancelLocation(clearFix: Boolean) {
        stopFollowingInternal()
        val wasLocating = state.locating
        clearLocationRequestWatch()
        if (clearFix) clearLocationExpiry()
        locationGeneration++
        permissionCompletionPending = false
        locations.cancel()
        state = state.copy(locating = false, awaitingLocationPermission = false,
            locationDiagnostics = finalLocationDiagnostics(publicationRejected = wasLocating),
            navigationSnapshot = if (clearFix) unavailableNavigation("NAVIGATION_CLEARED") else state.navigationSnapshot,
            displayOnlyLocationFix = if (clearFix) null else state.displayOnlyLocationFix,
            publishedAtElapsedNanos = if (clearFix) null else state.publishedAtElapsedNanos,
            locationMessage = if (!clearFix && state.locationFix != null) state.locationMessage else null)
    }

    /** Controller confirmation and successful UI publication have distinct final outcomes. */
    private fun finalLocationDiagnostics(publicationRejected: Boolean = false): MapLocationDiagnostics? {
        if (!locationDiagnosticsBound) return null
        val summary = locations.diagnostics ?: return null
        val previous = state.locationDiagnostics
        val alreadyRejected = previous != null && previous.requestGeneration == summary.requestGeneration &&
            previous.lastRejectionReason == "UI_PUBLICATION_REJECTED"
        return if ((publicationRejected || alreadyRejected) && summary.accepted > 0L) summary.copy(
            accepted = summary.accepted - 1L, rejected = summary.rejected + 1L,
            lastRejectionReason = "UI_PUBLICATION_REJECTED") else summary
    }

    private fun clearLocationExpiry() {
        clearLocationRequestWatch()
        locationExpiry?.let(main::removeCallbacks)
        locationExpiry = null
    }

    private fun clearLocationRequestWatch() {
        locationRequestWatch?.let(main::removeCallbacks)
        locationRequestWatch = null
    }

    /** VM-owned deadline also protects sources that never invoke their callback. */
    private fun scheduleRequestWatch(token: Long, startedAt: Long, requiredPrecise: Boolean) {
        clearLocationRequestWatch()
        locationRequestWatch = object : Runnable {
            override fun run() {
                if (closed.get() || token != locationGeneration || !state.locating || !canLocate()) return
                val now = SystemClock.elapsedRealtimeNanos()
                val access = locations.access()
                if (!access.granted || requiredPrecise && !access.precise || !access.enabled) {
                    cancelLocation(clearFix = true)
                    state = state.copy(navigationSnapshot = unavailableNavigation("LOCATION_ACCESS_CHANGED"),
                        locationMessage = "位置权限或系统定位已改变，请重新定位。")
                    return
                }
                if (now < startedAt || now - startedAt >= 30_000_000_000L) {
                    cancelLocation(clearFix = true)
                    state = state.copy(navigationSnapshot = unavailableNavigation(if (now < startedAt) "INVALID_MONOTONIC_TIME" else "REQUEST_TIMEOUT"),
                        locationDiagnostics = locations.diagnostics,
                        locationMessage = "30秒内未取得确认位置，请重新定位。")
                    return
                }
                val diagnostics = locations.diagnostics
                if (state.routeFollowingEnabled && diagnostics?.gpsProviderEnabled == false) {
                    cancelLocation(clearFix = true)
                    state = state.copy(navigationSnapshot = unavailableNavigation("GPS_DISABLED"),
                        locationMessage = "GPS已关闭，路线跟随已停止；开启后请重新开始。")
                    return
                }
                val reason = if (diagnostics?.gpsProviderEnabled == false) "GPS_DISABLED"
                    else if ((diagnostics?.rejected ?: 0L) > 0L) "QUALITY_REJECTED_WAITING"
                    else "REQUEST_PENDING"
                val waiting = if (state.routeFollowingEnabled && state.navigationSnapshot.fix != null)
                    state.navigationSnapshot else NavigationSnapshot(null, NavigationStatus.WAITING, reason)
                if (diagnostics != state.locationDiagnostics || waiting != state.navigationSnapshot) {
                    state = state.copy(locationDiagnostics = diagnostics, navigationSnapshot = waiting,
                        locationMessage = if (reason == "QUALITY_REJECTED_WAITING")
                            "已忽略不符合条件的定位回调，继续等待确认位置（最长30秒）。" else state.locationMessage)
                }
                main.postDelayed(this, minOf(LOCATION_ACCESS_CHECK_INTERVAL_MS,
                    (30_000_000_000L - (now - startedAt) + 999_999L) / 1_000_000L))
            }
        }.also { main.postDelayed(it, LOCATION_ACCESS_CHECK_INTERVAL_MS) }
    }

    /** Receipt/queue delay consumes the original observation's lifetime; route changes keep it. */
    private fun scheduleLocationExpiry(requestId: Long, observedAtNanos: Long, requiredPrecise: Boolean) {
        clearLocationExpiry()
        fun remainingNanos(): Long {
            val now = SystemClock.elapsedRealtimeNanos()
            if (observedAtNanos < 0L || now < observedAtNanos) return 0L
            return (LOCATION_MARKER_MAX_AGE_NANOS - (now - observedAtNanos)).coerceAtLeast(0L)
        }
        fun nextCheckDelayMs() = minOf(LOCATION_ACCESS_CHECK_INTERVAL_MS,
            (remainingNanos() + 999_999L) / 1_000_000L)
        // Keep the observation's original deadline while checking display access.
        // These checks never subscribe to another location or renew the marker's lifetime.
        locationExpiry = object : Runnable {
            override fun run() {
                if (closed.get() || state.locationRequestId != requestId || state.locationFix == null) return
                val remaining = remainingNanos()
                val now = SystemClock.elapsedRealtimeNanos()
                val expiredNavigation = runCatching {
                    state.navigationSnapshot.expireAt(now, MAP_LOCATION_MAX_AGE_NANOS)
                }.getOrElse { unavailableNavigation("INVALID_MONOTONIC_TIME") }
                if (expiredNavigation !== state.navigationSnapshot) {
                    state = state.copy(navigationSnapshot = expiredNavigation)
                    if (state.routeFollowingEnabled) updateRouteFollowing()
                }
                if (remaining > 0L) {
                    val access = locations.access()
                    val gpsDisabled = state.navigationSnapshot.fix != null && locations.diagnostics?.gpsProviderEnabled == false
                    if (!access.granted || requiredPrecise && !access.precise || !access.enabled || gpsDisabled) {
                        locationExpiry = null
                        if (state.routeFollowingEnabled) cancelLocation(clearFix = true)
                        state = state.copy(navigationSnapshot = unavailableNavigation(if (gpsDisabled) "GPS_DISABLED" else "LOCATION_ACCESS_CHANGED"), displayOnlyLocationFix = null,
                            publishedAtElapsedNanos = null, locationDiagnostics = locations.diagnostics,
                            locationMessage = "位置权限或系统定位已改变，请重新定位。")
                        return
                    }
                    main.postDelayed(this, nextCheckDelayMs())
                } else {
                    locationExpiry = null
                    if (state.routeFollowingEnabled) cancelLocation(clearFix = true)
                    state = state.copy(navigationSnapshot = unavailableNavigation("MARKER_EXPIRED"), displayOnlyLocationFix = null, publishedAtElapsedNanos = null, locationMessage = "上次定位结果已过期，请重新定位。")
                }
            }
        }.also { main.postDelayed(it, nextCheckDelayMs()) }
    }

    /** Only explicit visible-page use starts GPS polling; never a recording/background service. */
    fun startRouteFollowing(direction: RouteDirection = RouteDirection.FORWARD) {
        if (com.example.shanji.dev.navigation.BackgroundNavigation.state.active) return
        if (!canLocate() || state.loadingTrack || !state.routeAvailable) return
        val index = routeIndex ?: return
        val access = locations.access()
        if (!access.precise || !access.enabled || locations.diagnostics?.gpsProviderEnabled == false) {
            cancelLocation(clearFix = true)
            state = state.copy(locationMessage = "路线跟随需要精确位置与GPS；请在系统位置设置中开启后重新开始。")
            return
        }
        cancelLocation(clearFix = true)
        routeEngine = RouteFollowingEngine(index, preferredDirection = direction)
        traversalTracker = RouteTraversalTracker(index)
        state = state.copy(routeFollowingEnabled = true, routeFollowingDirection = direction,
            routeTraversal = RouteTraversalSnapshot(), routeFollowingSessionId = state.routeFollowingSessionId + 1,
            routeFollowingSnapshot = null, locationMessage = "正在等待新的GPS位置以跟随路线…")
        startLocation(access)
    }

    fun stopRouteFollowing() {
        if (closed.get()) return
        cancelLocation(clearFix = true)
        state = state.copy(locationMessage = "已停止路线跟随。")
    }

    private fun stopFollowingInternal() {
        followingEpoch++
        followingNext?.let(main::removeCallbacks)
        followingNext = null
        routeEngine?.reset()
        traversalTracker = null
        if (state.routeFollowingEnabled || state.routeFollowingSnapshot != null) {
            state = state.copy(routeFollowingEnabled = false, routeFollowingSnapshot = null)
        }
    }

    private fun updateRouteFollowing() {
        if (!state.routeFollowingEnabled) return
        val engine = routeEngine ?: return
        val result = engine.update(navigationSnapshot, trackingEpoch = followingEpoch)
        state = state.copy(routeFollowingSnapshot = result,
            routeTraversal = traversalTracker?.update(result, followingEpoch) ?: state.routeTraversal)
    }

    private fun scheduleFollowingNext() {
        followingNext?.let(main::removeCallbacks)
        val epoch = followingEpoch
        followingNext = Runnable {
            followingNext = null
            if (closed.get() || epoch != followingEpoch || !state.routeFollowingEnabled) return@Runnable
            if (!canLocate() || state.locating || routeEngine == null) {
                cancelLocation(clearFix = true)
                return@Runnable
            }
            // A polling fix refreshes the marker and green overlay, not the user camera.
            startLocation(locations.access(), moveCamera = false)
        }.also { main.postDelayed(it, 5000L) }
    }

    /** Explicit source/route intent, distinct from ordinary confirmed checkpoint updates. */
    fun onTrackSourceChanged() {
        if (closed.get()) return
        cancelLocation(clearFix = false)
        state = state.copy(routeCameraRequestId = ++cameraGeneration, routeTraversal = RouteTraversalSnapshot())
    }

    /** Called only while the map page is visible. Persisted consent is honored here, not at app startup. */
    fun onMapVisible() {
        if (closed.get()) return
        pageVisible = true
        if (canInitializeMapSdk(state) && !state.mapReady) initializeAfterConsent()
    }

    fun acceptConsent() {
        if (closed.get()) return
        if (!state.hasKey || state.consentAccepted) return
        consentRepository.setAccepted(true)
        state = acceptMapConsentState(state)
        initializeAfterConsent()
    }

    fun deferConsent() {
        if (closed.get()) return
        state = state.copy(consentDeferred = true)
    }

    fun reviewConsent() {
        if (closed.get()) return
        state = state.copy(consentDeferred = false)
    }

    fun withdrawConsent() {
        if (closed.get()) return
        cancelLocation(clearFix = true)
        val token = trackLoadGate.begin()
        trackLoads.discardPending()
        routeIndex = null
        routeEngine = null
        state = withdrawMapConsentState(state)
        state = state.copy(surfaceReady = false)
        initializationRequested = false
        runCatching { AMapConfiguration.withdrawConsent(getApplication()) }
            .onFailure {
                if (trackLoadGate.isCurrent(token)) state = state.copy(sdkError = true)
            }
    }

    /** Explicit retry leaves the automatic local fallback before SDK initialization. */
    fun retryOnlineMap() {
        if (closed.get() || !state.hasKey || !state.consentAccepted) return
        cancelLocation(clearFix = true)
        state = state.copy(localNavigationMode = false, sdkError = false, mapReady = false, surfaceReady = false)
        initializationRequested = false
        retryInitialization()
        if (state.sdkError) setLocalNavigationMode(true)
    }

    fun retryInitialization() {
        if (closed.get()) return
        if (canInitializeMapSdk(state)) initializeAfterConsent()
    }

    fun onSurfaceFailure(@Suppress("UNUSED_PARAMETER") detail: String) {
        if (closed.get() || state.localNavigationMode) return
        cancelLocation(clearFix = true)
        state = state.copy(mapReady = false, surfaceReady = false, sdkError = true, mapInitializing = false)
    }

    fun selectActivity(activity: SavedActivity?) {
        if (closed.get()) return
        onTrackSourceChanged()
        val token = trackLoadGate.begin()
        routeIndex = null
        routeEngine = null
        state = state.copy(routeAvailable = false, routeFollowingSnapshot = null)
        if (activity == null) {
            trackLoads.discardPending()
            state = state.copy(
                selectedActivityId = null,
                loadingTrack = false,
                displayTrack = null,
                trackOutline = null,
                trackError = null,
            )
            return
        }
        state = state.copy(
            selectedActivityId = activity.activity.id,
            loadingTrack = true,
            displayTrack = null,
            trackOutline = null,
            trackError = null,
        )
        val submitted = trackLoads.submit {
            if (closed.get() || !trackLoadGate.isCurrent(token)) return@submit
            var outline: TrackOutline? = null
            var loadedRouteIndex: RouteFollowingIndex? = null
            val result = runCatching {
                val loaded = trackReader?.invoke(activity)
                    ?: LocalImports.get(getApplication()).loadTrack(activity)
                if (closed.get() || !trackLoadGate.isCurrent(token)) return@submit
                when (loaded) {
                    is SavedTrackLoadResult.Loaded -> {
                        loadedRouteIndex = savedRouteReference(activity, loaded)?.let {
                            runCatching { RouteFollowingIndex.fromTrack(it) }.getOrNull()
                        }
                        outline = loaded.recordedProjection?.outline ?: TrackOutlineBuilder.build(loaded.track)
                            .copy(recoveryDisplayUnavailable = loaded.recoveryDisplayUnavailable)
                        if (loaded.recordedProjection != null) loaded.recordedProjection.displayTrack
                        else MapDisplayTrackBuilder.buildOrNull(
                            loaded.track,
                            maxDisplayPoints = MapDisplayTrackBuilder.DEFAULT_MAX_DISPLAY_POINTS,
                        )?.copy(recoveryDisplayUnavailable = loaded.recoveryDisplayUnavailable)
                    }
                    else -> throw IllegalStateException("SAVED_TRACK_UNAVAILABLE")
                }
            }
            if (closed.get() || !trackLoadGate.isCurrent(token)) return@submit
            main.post {
                if (!closed.get() && trackLoadGate.isCurrent(token)) {
                    routeIndex = loadedRouteIndex.takeIf { result.isSuccess }
                    state = applyMapTrackLoadResult(state, true, result, outline).copy(routeAvailable = routeIndex != null && routeIndex?.unsupportedReason == null)
                }
            }
        }
        if (!submitted) {
            state = applyMapTrackLoadResult(state, trackLoadGate.isCurrent(token),
                Result.failure(IllegalStateException("TRACK_LOAD_SCHEDULING_FAILED")))
        }
    }

    private fun initializeAfterConsent() {
        if (initializationRequested || state.mapReady || !canInitializeMapSdk(state)) return
        initializationRequested = true
        state = state.copy(mapInitializing = true, sdkError = false)
        try {
            initializeMapSdk(getApplication())
            state = state.copy(mapReady = true, mapInitializing = false, sdkError = false)
        } catch (_: Exception) {
            state = state.copy(mapReady = false, mapInitializing = false, sdkError = true)
        } finally {
            initializationRequested = false
        }
    }

    override fun onCleared() {
        closed.set(true)
        stopFollowingInternal()
        routeIndex = null
        routeEngine = null
        clearLocationExpiry()
        locationGeneration++
        locations.cancel()
        trackLoadGate.begin()
        trackLoads.close()
        executor.shutdownNow()
        if (state.navigationSnapshot.fix != null || state.displayOnlyLocationFix != null) {
        state = state.copy(locating = false, awaitingLocationPermission = false,
            navigationSnapshot = unavailableNavigation("VIEWMODEL_CLOSED"), displayOnlyLocationFix = null, publishedAtElapsedNanos = null)
        }
        super.onCleared()
    }

    private companion object {
        const val LOCATION_MARKER_MAX_AGE_NANOS = 30_000_000_000L
        const val LOCATION_ACCESS_CHECK_INTERVAL_MS = 500L
        fun readInitialState(application: Application): MapScreenState {
            val hasKey = runCatching { AMapConfiguration.hasKey(application) }.getOrDefault(false)
            val accepted = runCatching { MapConsentRepository(application).isAccepted() }.getOrDefault(false)
            return MapScreenState(hasKey = hasKey, consentAccepted = accepted)
        }
    }
}
