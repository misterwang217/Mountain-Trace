package com.example.shanji.dev.ui.map

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.MapView
import com.amap.api.maps.CameraUpdate
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.LatLngBounds
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.PolylineOptions
import com.amap.api.maps.model.BitmapDescriptorFactory
import com.amap.api.maps.model.Marker
import com.amap.api.maps.model.Polyline
import com.amap.api.maps.model.Circle
import com.amap.api.maps.model.CircleOptions
import com.example.shanji.dev.domain.track.MapDisplayTrack
import com.example.shanji.dev.ui.MapTrackLoadGate

@Composable
internal fun AMapSurface(
    track: MapDisplayTrack?,
    traversalOverlay: MapDisplayTrack? = null,
    locationFix: MapLocationFix? = null,
    locationRequestId: Long = 0,
    routeCameraRequestId: Long = 0,
    elevation: AMapElevationState? = null,
    localTerrainEnabled: Boolean = false,
    localTerrainRetryId: Int = 0,
    onLocalTerrainState: (LocalTerrainUiState) -> Unit = {},
    onReady: () -> Unit = {},
    onHidden: () -> Unit = {},
    onFailure: (String) -> Unit,
    modifier: Modifier = Modifier,
    recordingPosition: RecordingMapPosition? = null,
    onMapGesture: () -> Unit = {},
    ahead: com.example.shanji.dev.navigation.RouteAhead? = null,
    phoneHeading: Float? = null,
    aheadRequestId: Long = 0,
    hikingPresentation: Boolean = false,
    zoomRequest: Pair<Long, Float>? = null,
    showCustomZoom: Boolean = false,
    fullRecordingMap: Boolean = false,
    recordingMedia: List<com.example.shanji.dev.data.RecordingMediaItem> = emptyList(),
    onRecordingMetersPerDp: (Float) -> Unit = {},
) {
    val context = LocalContext.current
    if (!AMapConfiguration.canCreateMap(context)) {
        LaunchedEffect(context) { onFailure("map_consent_or_key_missing") }
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("地图尚未启用。请检查地图配置和隐私同意状态。")
        }
        return
    }

    val lifecycleOwner = context.findLifecycleOwner()
    if (lifecycleOwner == null) {
        LaunchedEffect(context) { onFailure("map_lifecycle_unavailable") }
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("地图暂时无法显示。")
        }
        return
    }

    val surfaceHostState = remember { mutableStateOf<MapSurfaceHost?>(null) }
    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            MapSurfaceHost(viewContext, onFailure, onReady).also { host ->
                surfaceHostState.value = host
                try {
                    val view = MapView(viewContext)
                    view.onCreate(Bundle())
                    host.mapView = view
                    view.map.setOnMapLoadedListener { host.ready() }
                    host.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                } catch (_: Exception) {
                    host.reportFailure("map_view_creation_failed")
                }
            }
        },
        update = { host ->
            try {
                host.onMapGesture = onMapGesture
                host.onRecordingMetersPerDp = onRecordingMetersPerDp
                host.render(track, traversalOverlay, locationFix, locationRequestId, routeCameraRequestId, elevation,
                    localTerrainEnabled, localTerrainRetryId, onLocalTerrainState, recordingPosition, ahead, phoneHeading,
                    aheadRequestId, hikingPresentation, zoomRequest, showCustomZoom, fullRecordingMap, recordingMedia)
            } catch (_: Exception) {
                host.reportFailure("map_render_failed")
            }
        },
        onRelease = { host ->
            host.destroy()
            onHidden()
            if (surfaceHostState.value === host) surfaceHostState.value = null
        },
    )

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> surfaceHostState.value?.resume()
                Lifecycle.Event.ON_PAUSE -> surfaceHostState.value?.pause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            surfaceHostState.value?.resume()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            surfaceHostState.value?.pause()
        }
    }
}

private class MapSurfaceHost(
    context: Context,
    private val onFailure: (String) -> Unit,
    private val onReady: () -> Unit,
) : FrameLayout(context) {
    var mapView: MapView? = null
    private var renderedTrack: MapDisplayTrack? = null
    private var hasRendered = false
    private var resumed = false
    private var destroyed = false
    private var elevationController: AMapElevationController? = null
    private var localTerrainController: AMapLocalTerrainController? = null
    private var mapLoaded = false
    private val cameraUpdateGate = MapTrackLoadGate()
    private val routeLines = mutableListOf<Polyline>()
    private val routeMarkers = mutableListOf<Marker>()
    private val mediaMarkers = mutableListOf<Marker>()
    private var renderedMedia = emptyList<com.example.shanji.dev.data.RecordingMediaItem>()
    private val startFlag by lazy { BitmapDescriptorFactory.fromBitmap(hikingFlagBitmap(resources.displayMetrics.density, true)) }
    private val endFlag by lazy { BitmapDescriptorFactory.fromBitmap(hikingFlagBitmap(resources.displayMetrics.density, false)) }
    private var renderedHikingPresentation = false
    private var renderedZoomRequest: Long? = null
    private var terrainCameraListenerInstalled = false
    private val traversalLines = mutableListOf<Polyline>()
    private var renderedAhead: com.example.shanji.dev.navigation.RouteAhead? = null
    private val aheadLines = mutableListOf<Polyline>()
    private var aheadMarker: Marker? = null
    private var aheadBitmap: android.graphics.Bitmap? = null
    private var renderedHeading: Float? = null
    private var renderedAheadRequest = 0L
    private var directionAssistActive = false
    private var renderedTraversal: MapDisplayTrack? = null
    private var positionMarker: Marker? = null
    private var positionBitmap: android.graphics.Bitmap? = null
    private var positionUncertainty: Circle? = null
    private var renderedLocationId = 0L
    private var renderedLocation: MapLocationFix? = null
    private var renderedRecordingPosition: RecordingMapPosition? = null
    private var recordingGuardEnabled = false
    private var recordingCentered = false
    private var recordingOverview = false
    private var recordingMapTouched = false
    private var lastRecordingViewportPoint: LatLng? = null
    private val checkRecordingViewport = Runnable { keepRecordingPositionVisible() }
    var onMapGesture: () -> Unit = {}
    var onRecordingMetersPerDp: (Float) -> Unit = {}
    private var renderedRouteCameraId = 0L
    private var consumedCameraId = -1L
    private val cameraScheduler = MapCameraScheduler(this) { mapView?.width?.let { it > 0 } == true &&
        mapView?.height?.let { it > 0 } == true }
    private val loadWatch = MapSurfaceLoadWatch(
        onReady = {
            mapLoaded = true
            cameraScheduler.ready()
            queueRecordingViewportCheck()
            elevationController?.ready()
            localTerrainController?.updateCoverage()
            onReady()
        },
        onFailure = { code ->
            cameraScheduler.cancel()
            elevationController?.pause()
            localTerrainController?.destroy()
            localTerrainController = null
            post { if (!destroyed) onFailure(code) }
        },
    )

    fun ready() { if (!destroyed) loadWatch.ready() }

    fun reportFailure(code: String) {
        if (!destroyed) loadWatch.fail(code)
    }

    fun resume() {
        if (destroyed || resumed) return
        resumed = true
        mapView?.onResume()
        loadWatch.resume()
        cameraScheduler.resume()
        elevationController?.resume()
        recordingOverview = false
        queueRecordingViewportCheck()
    }

    fun pause() {
        if (destroyed || !resumed) return
        resumed = false
        loadWatch.pause()
        cameraScheduler.pause()
        recordingMapTouched = false
        removeCallbacks(checkRecordingViewport)
        elevationController?.pause()
        mapView?.onPause()
    }

    fun destroy() {
        if (destroyed) return
        pause()
        destroyed = true
        loadWatch.destroy()
        cameraScheduler.destroy()
        cameraUpdateGate.begin()
        localTerrainController?.destroy()
        localTerrainController = null
        elevationController?.destroy()
        elevationController = null
        aheadLines.forEach { it.remove() }; aheadLines.clear()
        aheadMarker?.remove(); aheadMarker = null
        aheadBitmap?.recycle(); aheadBitmap = null
        positionUncertainty?.remove()
        positionUncertainty = null
        positionMarker?.remove()
        positionMarker = null
        positionBitmap?.recycle()
        positionBitmap = null
        mediaMarkers.forEach { it.remove() }; mediaMarkers.clear()
        mapView?.onDestroy()
        mapView = null
        removeAllViews()
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            if (recordingGuardEnabled) recordingMapTouched = true
            onMapGesture()
            if (directionAssistActive) {
                cameraScheduler.cancel()
                cameraUpdateGate.begin()
                consumedCameraId = maxOf(renderedLocationId, renderedRouteCameraId)
            }
        }
        val handled = elevationController?.touch(event) ?: super.dispatchTouchEvent(event)
        if (recordingMapTouched && event.actionMasked in setOf(
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL)) {
            recordingMapTouched = false
            queueRecordingViewportCheck()
        }
        return handled
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        queueRecordingViewportCheck()
    }

    fun render(track: MapDisplayTrack?, traversal: MapDisplayTrack?, fix: MapLocationFix?, requestId: Long, routeRequestId: Long,
        elevation: AMapElevationState?, localTerrainEnabled: Boolean, localTerrainRetryId: Int,
        onLocalTerrainState: (LocalTerrainUiState) -> Unit, recordingPosition: RecordingMapPosition? = null,
        ahead: com.example.shanji.dev.navigation.RouteAhead? = null, phoneHeading: Float? = null, aheadRequestId: Long = 0,
        hikingPresentation: Boolean = false, zoomRequest: Pair<Long, Float>? = null, showCustomZoom: Boolean = false,
        fullRecordingMap: Boolean = false, recordingMedia: List<com.example.shanji.dev.data.RecordingMediaItem> = emptyList()) {
        if (destroyed || loadWatch.isTerminal || mapView == null) return
        val activeMap = mapView?.map ?: return
        if (fullRecordingMap && !recordingGuardEnabled) {
            recordingGuardEnabled = true
            activeMap.uiSettings.isZoomControlsEnabled = false
            activeMap.uiSettings.isCompassEnabled = false
            activeMap.uiSettings.isRotateGesturesEnabled = false
            activeMap.uiSettings.isTiltGesturesEnabled = false
            activeMap.setOnCameraChangeListener(object : AMap.OnCameraChangeListener {
                override fun onCameraChange(position: com.amap.api.maps.model.CameraPosition) = Unit
                override fun onCameraChangeFinish(position: com.amap.api.maps.model.CameraPosition) {
                    publishRecordingScale(activeMap)
                    queueRecordingViewportCheck()
                }
            })
        }
        if (recordingMedia != renderedMedia) {
            mediaMarkers.forEach { it.remove() }; mediaMarkers.clear()
            recordingMedia.forEach { entry ->
                val point = AMapCoordinateAdapter.convert(context, entry.coordinate)
                val hue = if (entry.photo == null) BitmapDescriptorFactory.HUE_ORANGE else BitmapDescriptorFactory.HUE_AZURE
                mediaMarkers += activeMap.addMarker(MarkerOptions().position(LatLng(point.latitude, point.longitude))
                    .title(entry.title).icon(BitmapDescriptorFactory.defaultMarker(hue)).zIndex(9f))
            }
            renderedMedia = recordingMedia
        }
        if (localTerrainEnabled || localTerrainController != null) {
            val terrain = localTerrainController ?: AMapLocalTerrainController(this, activeMap).also { localTerrainController = it }
            if (elevation == null && !terrainCameraListenerInstalled) {
                activeMap.setOnCameraChangeListener(object : AMap.OnCameraChangeListener {
                    override fun onCameraChange(position: com.amap.api.maps.model.CameraPosition) = Unit
                    override fun onCameraChangeFinish(position: com.amap.api.maps.model.CameraPosition) {
                        localTerrainController?.updateCoverage()
                    }
                })
                terrainCameraListenerInstalled = true
            }
            terrain.render(localTerrainEnabled, localTerrainRetryId, onLocalTerrainState)
        }
        if (elevation != null) {
            cameraScheduler.cancel()
            val controller = elevationController ?: AMapElevationController(this, mapView!!.map, ::reportFailure,
                onViewportChanged = { localTerrainController?.updateCoverage() },
                isTerrainAreaLoaded = { localTerrainController?.isAreaLoaded(it) == true }).also {
                elevationController = it
                if (mapLoaded) it.ready()
                if (resumed) it.resume()
            }
            controller.render(elevation)
            return
        }
        if (showCustomZoom) {
            activeMap.uiSettings.isZoomControlsEnabled = false
            if (zoomRequest == null) renderedZoomRequest = null
            else if (zoomRequest.first != renderedZoomRequest && resumed && mapLoaded) {
                renderedZoomRequest = zoomRequest.first
                activeMap.moveCamera(CameraUpdateFactory.zoomBy(zoomRequest.second))
            }
        }
        val hikingStyleChanged = renderedHikingPresentation != hikingPresentation
        renderedHikingPresentation = hikingPresentation
        directionAssistActive = ahead != null || phoneHeading != null
        if (phoneHeading != null && phoneHeading.isFinite() && resumed && mapLoaded &&
            (renderedHeading != phoneHeading || renderedLocation != fix)) {
            val camera = com.amap.api.maps.model.CameraPosition.Builder(activeMap.cameraPosition)
                .bearing(phoneHeading).tilt(0f)
            if (renderedLocation != fix) fix?.let {
                val point = AMapCoordinateAdapter.convert(context, it.coordinate)
                camera.target(LatLng(point.latitude, point.longitude))
            }
            activeMap.moveCamera(CameraUpdateFactory.newCameraPosition(camera.build()))
        }
        renderedHeading = phoneHeading
        if (ahead != renderedAhead || hikingStyleChanged) {
            aheadLines.forEach { it.remove() }; aheadLines.clear()
            aheadMarker?.remove(); aheadMarker = null
            aheadBitmap?.recycle(); aheadBitmap = null
            renderedAhead = ahead
            ahead?.let { window ->
                val points = AMapCoordinateAdapter.convert(context, window.track).flatten().map { LatLng(it.latitude, it.longitude) }
                if (points.size > 1) {
                    aheadLines += activeMap.addPolyline(PolylineOptions().addAll(points)
                        .width(7f * resources.displayMetrics.density).color(Color.WHITE).zIndex(4f))
                    aheadLines += activeMap.addPolyline(PolylineOptions().addAll(points)
                        .width(4f * resources.displayMetrics.density).color(hikingAheadColor).zIndex(5f))
                    val bitmap = if (hikingPresentation) hikingAheadBitmap(resources.displayMetrics.density, window.bearing)
                        else recordingPositionBitmap(resources.displayMetrics.density, window.bearing)
                    aheadMarker = activeMap.addMarker(MarkerOptions().position(points.last())
                        .icon(BitmapDescriptorFactory.fromBitmap(bitmap)).anchor(.5f, .5f).setFlat(true)
                        .title("参考路线前方").zIndex(6f))
                    aheadBitmap = bitmap
                }
            }
        }
        val focusAhead = aheadRequestId != renderedAheadRequest
        renderedAheadRequest = aheadRequestId
        if (focusAhead && ahead != null && fix != null) {
            val points = AMapCoordinateAdapter.convert(context, ahead.track).flatten()
            val location = AMapCoordinateAdapter.convert(context, fix.coordinate)
            if (points.size > 1) {
                val bounds = LatLngBounds.Builder().apply {
                    points.forEach { include(LatLng(it.latitude, it.longitude)) }
                    include(LatLng(location.latitude, location.longitude))
                }.build()
                val token = cameraUpdateGate.begin()
                cameraScheduler.cancel()
                val update = if (hikingPresentation) hikingBounds(bounds) else CameraUpdateFactory.newLatLngBounds(bounds, 56)
                scheduleCamera(update, token, MapCameraIntent.POSITION,
                    maxOf(routeRequestId, requestId))
            }
        }
        val routeChanged = !hasRendered || renderedTrack != track || hikingStyleChanged
        val positionIntentChanged = renderedLocationId != requestId
        val recordingPointChanged = renderedRecordingPosition?.coordinate != recordingPosition?.coordinate
        val positionChanged = renderedLocation != fix || positionIntentChanged || recordingPointChanged || hikingStyleChanged
        // Turning in place changes only the icon, never the camera intent.
        if (!positionChanged && recordingPosition != null && renderedRecordingPosition != recordingPosition) {
            positionMarker?.let { marker ->
                val bitmap = recordingPositionBitmap(resources.displayMetrics.density, recordingPosition.heading, showNorth = true)
                marker.setIcon(BitmapDescriptorFactory.fromBitmap(bitmap))
                positionBitmap?.recycle()
                positionBitmap = bitmap
            }
            renderedRecordingPosition = recordingPosition
        }
        val routeIntentChanged = renderedRouteCameraId != routeRequestId
        val traversalChanged = renderedTraversal != traversal || hikingStyleChanged
        if (!routeChanged && !positionChanged && !routeIntentChanged && !traversalChanged) return
        val decision = if (fullRecordingMap && routeRequestId == 0L && requestId == 0L) {
            MapCameraDecision(MapCameraIntent.NONE, false, consumedCameraId)
        } else mapCameraRenderDecision(routeChanged, positionChanged, routeIntentChanged,
            track != null && track.displayPointCount > 0, fix != null, routeRequestId, requestId, consumedCameraId,
            positionIntentChanged)
        val cameraToken = if (decision.invalidate && !(focusAhead && ahead != null)) cameraUpdateGate.begin() else null
        val cameraIntent = if (focusAhead && ahead != null) MapCameraIntent.NONE else decision.intent
        if (fullRecordingMap) {
            if (routeIntentChanged && cameraIntent == MapCameraIntent.ROUTE) recordingOverview = true
            else if (recordingPointChanged || positionIntentChanged) recordingOverview = false
        }
        renderedRouteCameraId = routeRequestId
        renderedTrack = track
        hasRendered = true
        val map = mapView?.map ?: return
        if (recordingPosition != null) {
            // Keep north fixed while the phone heading rotates the arrow.
            map.uiSettings.isRotateGesturesEnabled = false
            map.uiSettings.isTiltGesturesEnabled = false
        }
        if (decision.invalidate && !(focusAhead && ahead != null)) cameraScheduler.cancel()
        if (positionChanged) {
            positionUncertainty?.remove()
            positionUncertainty = null
            positionMarker?.remove()
            positionMarker = null
            positionBitmap?.recycle()
            positionBitmap = null
            renderedLocation = fix
            renderedRecordingPosition = recordingPosition
            renderedLocationId = requestId
            fix?.let {
                val point = AMapCoordinateAdapter.convert(context, it.coordinate)
                val position = LatLng(point.latitude, point.longitude)
                mapLocationUncertaintyOptions(position, it)?.let { options ->
                    positionUncertainty = map.addCircle(options)
                }
                val options = MarkerOptions().position(position)
                    .title(if (recordingPosition != null) "最近保存位置" else if (it.approximate) "本次大致定位" else "本次定位位置")
                    .snippet(if (recordingPosition != null) "位置随轨迹保存更新，箭头随手机朝向转动。"
                        else "半透明圈为报告精度估计，不保证实际位置在圈内。")
                if (recordingPosition != null) {
                    val bitmap = recordingPositionBitmap(resources.displayMetrics.density, recordingPosition.heading, showNorth = true)
                    options.icon(BitmapDescriptorFactory.fromBitmap(bitmap)).anchor(0.5f, 0.5f).zIndex(10f)
                    positionMarker = map.addMarker(options)
                    positionBitmap = bitmap
                } else if (hikingPresentation) {
                    val bitmap = hikingLocationBitmap(resources.displayMetrics.density)
                    positionMarker = map.addMarker(options.icon(BitmapDescriptorFactory.fromBitmap(bitmap))
                        .anchor(.5f, .5f).zIndex(10f))
                    positionBitmap = bitmap
                } else positionMarker = map.addMarker(options)
            }
        }
        val segments = if (routeChanged || cameraIntent == MapCameraIntent.ROUTE)
            track?.let { AMapCoordinateAdapter.convert(context, it) }.orEmpty() else emptyList()
        val allPoints = segments.flatten()
        if (routeChanged) {
            routeLines.forEach { it.remove() }
            routeMarkers.forEach { it.remove() }
            routeLines.clear()
            routeMarkers.clear()
            segments.forEach { segment ->
                val positions = segment.map { LatLng(it.latitude, it.longitude) }
                when (positions.size) {
                    0 -> Unit
                    1 -> routeMarkers += map.addMarker(MarkerOptions().position(positions.single()))
                    else -> {
                        val density = resources.displayMetrics.density
                        if (hikingPresentation) routeLines += map.addPolyline(PolylineOptions()
                            .addAll(positions).width(7f * density).color(Color.WHITE).zIndex(1f))
                        routeLines += map.addPolyline(PolylineOptions().addAll(positions)
                            .width(if (hikingPresentation || recordingPosition != null) 3.5f * density else 8f)
                            .color(when {
                                hikingPresentation -> hikingRouteColor
                                recordingPosition != null -> hikingAheadColor
                                else -> Color.rgb(28, 105, 180)
                            }).zIndex(1.1f))
                    }
                }
            }
            if (hikingPresentation && allPoints.isNotEmpty()) {
                val endpoints = if (allPoints.size == 1) listOf(allPoints.first()) else listOf(allPoints.first(), allPoints.last())
                endpoints.forEachIndexed { index, point ->
                    routeMarkers += map.addMarker(MarkerOptions().position(LatLng(point.latitude, point.longitude))
                        .title(if (index == 0) "起点" else "终点")
                        .icon(if (index == 0) startFlag else endFlag)
                        .anchor(.25f, 20f / 24f).zIndex(7f))
                }
            }
            if (recordingPosition != null && allPoints.isNotEmpty()) {
                routeMarkers += map.addMarker(MarkerOptions()
                    .position(LatLng(allPoints.first().latitude, allPoints.first().longitude))
                    .title("起点").icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_GREEN)))
            }
        }

        // Overlay changes are display-only: never create a camera intent or recreate the map.
        if (traversalChanged) {
            traversalLines.forEach { it.remove() }
            traversalLines.clear()
            renderedTraversal = traversal
            (if (hikingPresentation) null else traversal)?.let { AMapCoordinateAdapter.convert(context, it) }.orEmpty().forEach { segment ->
                if (segment.size > 1) traversalLines += map.addPolyline(PolylineOptions()
                    .addAll(segment.map { LatLng(it.latitude, it.longitude) })
                    .width(12f).color(Color.rgb(34, 153, 84)).zIndex(2f))
            }
        }

        // The latest explicit intent owns the camera. Pending route reads invalidate old
        // posts immediately, then fit only when their real data arrives.
        if (cameraIntent == MapCameraIntent.POSITION && cameraToken != null) {
            positionMarker?.position?.let { position ->
                val update = CameraUpdateFactory.newLatLngZoom(position,
                    if (fullRecordingMap && recordingCentered) map.cameraPosition.zoom
                    else if (recordingPosition != null) RECORDING_INITIAL_ZOOM else fix?.let(::mapLocationZoom) ?: SINGLE_POINT_ZOOM)
                scheduleCamera(update, cameraToken, cameraIntent, decision.consumedId)
            }
            return
        }
        if (fullRecordingMap && recordingPointChanged) queueRecordingViewportCheck()
        if (cameraIntent != MapCameraIntent.ROUTE || allPoints.isEmpty()) return

        val distinctPoints = allPoints.distinctBy { it.latitude to it.longitude }
        val cameraUpdate = if (distinctPoints.size == 1) {
            CameraUpdateFactory.newLatLngZoom(
                LatLng(distinctPoints.single().latitude, distinctPoints.single().longitude),
                SINGLE_POINT_ZOOM,
            )
        } else {
            val bounds = LatLngBounds.Builder().apply {
                distinctPoints.forEach { include(LatLng(it.latitude, it.longitude)) }
            }.build()
            if (hikingPresentation) hikingBounds(bounds) else CameraUpdateFactory.newLatLngBounds(bounds, CAMERA_PADDING_PX)
        }
        if (cameraToken != null) scheduleCamera(cameraUpdate, cameraToken, cameraIntent, decision.consumedId)
    }

    private fun queueRecordingViewportCheck() {
        if (!recordingGuardEnabled) return
        removeCallbacks(checkRecordingViewport)
        post(checkRecordingViewport)
    }

    private fun keepRecordingPositionVisible() {
        if (!resumed || !mapLoaded || recordingOverview || recordingMapTouched || destroyed || loadWatch.isTerminal) return
        val view = mapView ?: return
        if (view.width <= 0 || view.height <= 0) return
        val position = positionMarker?.position ?: return
        try {
            val map = view.map
            val metersPerDp = publishRecordingScale(map)
            val screen = map.projection.toScreenLocation(position)
            val margin = (64 * resources.displayMetrics.density).toInt()
            val positionAdvanced = lastRecordingViewportPoint != position
            lastRecordingViewportPoint = position
            if (!recordingCentered || recordingArrowNearEdge(screen.x, screen.y, view.width, view.height, margin)) {
                val camera = map.cameraPosition
                if (recordingCentered && camera.target == position) return
                val zoom = when {
                    !recordingCentered -> RECORDING_INITIAL_ZOOM
                    positionAdvanced -> recordingZoomAfterEdge(camera.zoom, metersPerDp)
                    else -> camera.zoom
                }
                recordingCentered = true
                map.moveCamera(CameraUpdateFactory.newLatLngZoom(position, zoom))
            }
        } catch (_: Exception) {
            reportFailure("map_camera_failed")
        }
    }

    private fun publishRecordingScale(map: AMap): Float {
        val metersPerDp = map.scalePerPixel * resources.displayMetrics.density
        if (metersPerDp.isFinite() && metersPerDp > 0f) onRecordingMetersPerDp(metersPerDp)
        return metersPerDp
    }

    private fun hikingBounds(bounds: LatLngBounds): CameraUpdate {
        val density = resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()
        return CameraUpdateFactory.newLatLngBoundsRect(bounds, px(24), px(68), px(92), px(26))
    }

    private fun scheduleCamera(update: CameraUpdate, token: Long, intent: MapCameraIntent, consumedId: Long) {
        cameraScheduler.submit(intent, execute = {
            if (destroyed || loadWatch.isTerminal || !cameraUpdateGate.isCurrent(token)) false else try {
                val activeMap = mapView?.map
                if (activeMap == null) false else {
                    activeMap.moveCamera(update)
                    renderedHeading?.let { activeMap.moveCamera(CameraUpdateFactory.changeBearing(it)) }
                    true
                }
            } catch (_: Exception) { reportFailure("map_camera_failed"); false }
        }, completed = { consumedCameraId = consumedId })
    }

    private companion object {
        const val SINGLE_POINT_ZOOM = 14f
        const val RECORDING_INITIAL_ZOOM = 18f
        const val CAMERA_PADDING_PX = 48
    }
}

/** A reference bar 100 dp wide spans 100 m at the automatic zoom-out limit. */
internal fun recordingZoomAfterEdge(zoom: Float, metersPerDp: Float): Float {
    if (!metersPerDp.isFinite() || metersPerDp <= 0f || metersPerDp >= .999f) return zoom
    val remaining = kotlin.math.log2(1f / metersPerDp)
    return zoom - minOf(.5f, remaining)
}

internal fun recordingArrowNearEdge(x: Int, y: Int, width: Int, height: Int, margin: Int): Boolean {
    val horizontal = minOf(margin, width / 4)
    val vertical = minOf(margin, height / 4)
    return x < horizontal || x >= width - horizontal || y < vertical || y >= height - vertical
}

/** Display-only reported uncertainty, centered on the same converted position as the marker. */
internal fun mapLocationUncertaintyOptions(position: LatLng, fix: MapLocationFix): CircleOptions? {
    // Zero is not a useful area estimate; do not imply a certified exact position.
    if (fix.accuracyM <= 0f) return null
    return CircleOptions().center(position).radius(fix.accuracyM.toDouble())
        .fillColor(Color.argb(28, 28, 105, 180))
        .strokeColor(Color.argb(100, 28, 105, 180)).strokeWidth(2f)
        .zIndex(-1f)
}

/** Close street view for a small estimate; broader estimates must not look equally exact. */
internal fun mapLocationZoom(fix: MapLocationFix): Float = when {
    fix.accuracyM <= 0f -> 14f
    fix.accuracyM <= 20f -> 18f
    fix.accuracyM <= 100f -> 16f
    fix.accuracyM <= 1000f -> 14f
    else -> 11f
}

internal enum class MapCameraIntent { NONE, POSITION, ROUTE }

internal data class MapCameraDecision(val intent: MapCameraIntent, val invalidate: Boolean, val consumedId: Long)

/** Position and route IDs share the VM's explicit-intent clock, not IO completion order. */
internal fun mapCameraDecision(routeChanged: Boolean, positionChanged: Boolean, hasRoute: Boolean,
    hasPosition: Boolean, routeId: Long, positionId: Long, consumedId: Long): MapCameraDecision {
    val latest = maxOf(routeId, positionId)
    // A recreated surface has no previous camera. A cleared fix's clock must not
    // suppress its first route fit; consume that clock so ordinary updates stay still.
    if (consumedId < 0 && hasRoute && !hasPosition) {
        return MapCameraDecision(MapCameraIntent.ROUTE, true, latest)
    }
    if (latest > consumedId) {
        val intent = when {
            latest == 0L && hasRoute -> MapCameraIntent.ROUTE
            routeId > positionId && hasRoute -> MapCameraIntent.ROUTE
            positionId >= routeId && hasPosition -> MapCameraIntent.POSITION
            else -> MapCameraIntent.NONE
        }
        return MapCameraDecision(intent, true, if (intent == MapCameraIntent.NONE) consumedId else latest)
    }
    return MapCameraDecision(MapCameraIntent.NONE,
        (positionChanged && !hasPosition) || (routeChanged && !hasRoute && routeId >= positionId), consumedId)
}

private fun Context.findLifecycleOwner(): LifecycleOwner? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is LifecycleOwner) return current
        current = current.baseContext
    }
    return current as? LifecycleOwner
}

/** An overlay-only render must not consume or reschedule any pending explicit camera request. */
internal fun mapCameraRenderDecision(routeChanged: Boolean, positionChanged: Boolean, routeIntentChanged: Boolean,
    hasRoute: Boolean, hasPosition: Boolean, routeId: Long, positionId: Long, consumedId: Long,
    positionIntentChanged: Boolean = positionChanged): MapCameraDecision =
    if (!routeChanged && !routeIntentChanged && !positionIntentChanged && hasPosition)
        MapCameraDecision(MapCameraIntent.NONE, false, consumedId)
    else if (!routeChanged && !positionChanged && !routeIntentChanged) MapCameraDecision(MapCameraIntent.NONE, false, consumedId)
    else mapCameraDecision(routeChanged, positionChanged, hasRoute, hasPosition, routeId, positionId, consumedId)
