package com.example.shanji.dev.ui.map

import android.graphics.Color
import android.graphics.Point
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.model.*
import com.example.shanji.dev.domain.track.*

internal data class ElevationSdkCamera(val latitude: Double, val longitude: Double, val zoom: Float)
internal data class AMapElevationState(
    val geometry: AMapElevationGeometry,
    val drawEdges: List<Pair<ElevationSample, ElevationSample>>,
    val highlightEdges: List<Pair<ElevationSample, ElevationSample>>,
    val window: ElevationWindow,
    val selected: ElevationPosition?,
    val fitRequest: Int,
    val savedCamera: ElevationSdkCamera?,
    val onCamera: (ElevationSdkCamera) -> Unit,
    val onSelect: (ElevationPosition) -> Unit,
    val focusRequest: Int = 0,
    val terrainFitRequest: Int = 0,
    val terrainZoom: ElevationTerrainZoom? = null,
    val terrainAreaRequest: Int = 0,
    val terrainAreaTarget: ElevationTerrainArea? = null,
    val terrainAreas: List<ElevationTerrainArea> = emptyList(),
)

/** Reuses the existing surface lifecycle; owns only terrain overlays and terrain camera intent. */
internal class AMapElevationController(private val host: View, private val map: AMap,
    private val onFailure: (String) -> Unit, private val onViewportChanged: () -> Unit = {},
    private val isTerrainAreaLoaded: (ElevationTerrainArea) -> Boolean = { false }) {
    private var state: AMapElevationState? = null
    private var geometry: AMapElevationGeometry? = null
    private var lastWindow: ElevationWindow? = null
    private var lastSelected: ElevationPosition? = null
    private var hadSelection = false
    private var fitRequest = -1
    private var focusRequest: Int? = null
    private var terrainFitRequest: Int? = null
    private var terrainAreaRequest: Int? = null
    private var hasCamera = false
    private var multi = false
    private var active = false
    private var destroyed = false
    private val lines = mutableListOf<Polyline>()
    private val highlights = mutableListOf<Polyline>()
    private val endpoints = mutableListOf<Marker>()
    private data class Label(val anchor: LatLng, val marker: Marker, val width: Int, val height: Int)
    private val endpointLabels = mutableListOf<Label>()
    private var selectionLabel: Label? = null
    private var marker: Marker? = null
    private val scheduler = MapCameraScheduler(host)
    init {
        map.uiSettings.setAllGesturesEnabled(false)
        map.uiSettings.isZoomControlsEnabled = false
        map.setOnCameraChangeListener(object : AMap.OnCameraChangeListener {
            override fun onCameraChange(position: CameraPosition?) { if (!destroyed) layoutLabels() }
            override fun onCameraChangeFinish(position: CameraPosition?) {
                if (!destroyed && hasCamera && position != null) state?.onCamera?.invoke(
                    ElevationSdkCamera(position.target.latitude, position.target.longitude, position.zoom))
                if (!destroyed) { layoutLabels(); onViewportChanged() }
            }
        })
    }
    private val scale = ScaleGestureDetector(host.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            map.moveCamera(CameraUpdateFactory.zoomBy(elevationReverseZoomDelta(detector.scaleFactor),
                Point(detector.focusX.toInt(), detector.focusY.toInt())))
            return true
        }
    })
    private val gestures = GestureDetector(host.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true
        override fun onScroll(first: MotionEvent?, current: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!multi) map.moveCamera(CameraUpdateFactory.scrollBy(dx, dy))
            return true
        }
        override fun onSingleTapUp(event: MotionEvent): Boolean {
            if (multi) return true
            val current = state ?: return true
            val projection = map.projection
            val target = projection.fromScreenLocation(Point(event.x.toInt(), event.y.toInt()))
            val tolerance = projection.fromScreenLocation(Point((event.x + 22 * host.resources.displayMetrics.density).toInt(), event.y.toInt()))
            current.geometry.hit(AMapDisplayCoordinate(target.latitude, target.longitude),
                AMapDisplayCoordinate(tolerance.latitude, tolerance.longitude))?.let(current.onSelect)
            return true
        }
    })
    fun touch(event: MotionEvent): Boolean {
        if (destroyed || !active || !hasCamera) return true
        try {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                multi = false
                scheduler.cancel()
                host.parent?.requestDisallowInterceptTouchEvent(true)
            }
            if (event.pointerCount > 1) multi = true
            scale.onTouchEvent(event)
            gestures.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
                host.parent?.requestDisallowInterceptTouchEvent(false)
        } catch (_: Exception) { onFailure("terrain_map_gesture_failed") }
        return true
    }
    fun ready() = scheduler.ready()
    fun resume() { active = true; scheduler.resume() }
    fun pause() { active = false; scheduler.pause(); host.parent?.requestDisallowInterceptTouchEvent(false) }
    fun destroy() {
        destroyed = true
        scheduler.destroy()
        map.setOnCameraChangeListener(null)
        lines.forEach { it.remove() }; highlights.forEach { it.remove() }; endpoints.forEach { it.remove() }
        marker?.remove()
        endpointLabels.forEach { it.marker.remove() }; endpointLabels.clear()
        selectionLabel?.marker?.remove(); selectionLabel = null
    }
    fun render(next: AMapElevationState) {
        state = next
        // A newly created map must not replay a previous view's transient focus request.
        val focusChanged = focusRequest?.let { it != next.focusRequest } ?: false
        focusRequest = next.focusRequest
        val terrainFitChanged = terrainFitRequest?.let { it != next.terrainFitRequest } ?: false
        terrainFitRequest = next.terrainFitRequest
        val areaRequestChanged = terrainAreaRequest?.let { it != next.terrainAreaRequest } ?: false
        terrainAreaRequest = next.terrainAreaRequest
        val changed = geometry !== next.geometry
        if (changed) {
            geometry = next.geometry
            lines.forEach { it.remove() }; lines.clear()
            endpoints.forEach { it.remove() }; endpoints.clear()
            endpointLabels.forEach { it.marker.remove() }; endpointLabels.clear()
            addLines(next.drawEdges, null, lines, hikingAheadColor, 6f)
            val samples = next.geometry.analysis.samples
            listOfNotNull(samples.firstOrNull(), samples.lastOrNull()?.takeIf { samples.size > 1 }).forEachIndexed { index, sample ->
                endpoints += map.addMarker(MarkerOptions().position(latLng(next.geometry.coordinate(sample)))
                    .title(if (index == 0) "起点" else "终点")
                    .icon(BitmapDescriptorFactory.fromBitmap(hikingFlagBitmap(
                        host.resources.displayMetrics.density, start = index == 0, mirror = index != 0)))
                    .anchor(if (index == 0) .25f else .75f, 20f / 24f).zIndex(8f))
                endpointLabels += addLabel(latLng(next.geometry.coordinate(sample)),
                    elevationEndpointLabel(if (index == 0) "起点" else "终点", sample.rawElevationM),
                    4f)
            }
        }
        if (changed || lastWindow != next.window || hadSelection != (next.selected != null)) {
            highlights.forEach { it.remove() }; highlights.clear()
            if (next.selected != null) addLines(next.highlightEdges, next.window, highlights, Color.rgb(255, 130, 0), 11f)
            lastWindow = next.window; hadSelection = next.selected != null
        }
        if (changed || fitRequest != next.fitRequest) {
            val restore = if (fitRequest == -1) next.savedCamera else null
            fitRequest = next.fitRequest
            scheduler.submit(MapCameraIntent.ROUTE, execute = {
                try {
                    if (restore != null) map.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition(
                        LatLng(restore.latitude, restore.longitude), restore.zoom, 0f, 0f)))
                    else {
                        val points = next.geometry.analysis.samples.map { latLng(next.geometry.coordinate(it)) }
                        if (points.distinct().size <= 1) points.firstOrNull()?.let { map.moveCamera(CameraUpdateFactory.newLatLngZoom(it, 14f)) }
                        else map.moveCamera(CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().apply { points.forEach { include(it) } }.build(), 36))
                    }
                    hasCamera = true
                    val camera = map.cameraPosition
                    next.onCamera(ElevationSdkCamera(camera.target.latitude, camera.target.longitude, camera.zoom))
                    true
                } catch (_: Exception) { onFailure("terrain_map_camera_failed"); false }
            }, completed = {})
        }
        val selectionChanged = lastSelected != next.selected
        lastSelected = next.selected
        if (next.selected == null) {
            marker?.remove(); marker = null
            selectionLabel?.marker?.remove(); selectionLabel = null
        }
        else {
            val coordinate = latLng(next.geometry.coordinate(next.selected))
            if (marker == null) marker = map.addMarker(MarkerOptions().position(coordinate)
                .icon(BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_ORANGE)).zIndex(5f))
            else marker?.position = coordinate
            if (selectionLabel == null || selectionChanged || changed) {
                selectionLabel?.marker?.remove()
                selectionLabel = addLabel(coordinate, elevationSelectionLabel(next.selected), 6f)
            }
            if (selectionChanged && hasCamera) {
                val screen = map.projection.toScreenLocation(coordinate)
                val margin = 24 * host.resources.displayMetrics.density
                if (screen.x < margin || screen.y < margin || screen.x > host.width - margin || screen.y > host.height - margin)
                    map.moveCamera(CameraUpdateFactory.newLatLng(coordinate)) // Keep zoom, tilt and bearing.
            }
        }
        if (focusChanged && next.selected != null) {
            scheduler.submit(MapCameraIntent.ROUTE, execute = {
                try {
                    val current = state
                    val position = current?.selected
                    if (current == null || position == null || current.geometry !== next.geometry) false
                    else {
                        val target = latLng(current.geometry.coordinate(position))
                        if (hasCamera) map.moveCamera(CameraUpdateFactory.newLatLng(target))
                        else map.moveCamera(CameraUpdateFactory.newLatLngZoom(target, current.savedCamera?.zoom ?: 14f))
                        hasCamera = true
                        val camera = map.cameraPosition
                        current.onCamera(ElevationSdkCamera(camera.target.latitude, camera.target.longitude, camera.zoom))
                        true
                    }
                } catch (_: Exception) { onFailure("terrain_map_focus_failed"); false }
            }, completed = {})
        }
        if (terrainFitChanged && next.terrainZoom != null) {
            scheduler.submit(MapCameraIntent.ROUTE, execute = {
                try {
                    val current = state
                    val zoom = current?.terrainZoom
                    if (current == null || zoom == null || current.geometry !== next.geometry) false
                    else {
                        val position = current.selected
                        if (position != null) {
                            map.moveCamera(CameraUpdateFactory.newLatLngZoom(latLng(current.geometry.coordinate(position)),
                                zoom.clamp(map.cameraPosition.zoom)))
                        } else {
                            val points = current.geometry.analysis.samples.map { latLng(current.geometry.coordinate(it)) }
                            if (points.distinct().size <= 1) points.firstOrNull()?.let {
                                map.moveCamera(CameraUpdateFactory.newLatLngZoom(it, zoom.clamp(14f)))
                            } else {
                                map.moveCamera(CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().apply { points.forEach { include(it) } }.build(), 36))
                                map.moveCamera(CameraUpdateFactory.zoomTo(zoom.clamp(map.cameraPosition.zoom)))
                            }
                        }
                        hasCamera = true
                        val camera = map.cameraPosition
                        current.onCamera(ElevationSdkCamera(camera.target.latitude, camera.target.longitude, camera.zoom))
                        onViewportChanged()
                        true
                    }
                } catch (_: Exception) { onFailure("terrain_map_fit_failed"); false }
            }, completed = {})
        }
        if (areaRequestChanged) {
            val requested = currentTerrainArea(next.terrainAreaTarget, next.terrainAreas)
            if (requested != null) scheduler.submit(MapCameraIntent.ROUTE, execute = {
                try {
                    val current = state
                    val area = currentTerrainArea(requested, current?.terrainAreas.orEmpty())
                    if (current == null || current.geometry !== next.geometry || area == null ||
                        current.terrainAreaRequest != next.terrainAreaRequest || !isTerrainAreaLoaded(area)) false
                    else {
                        val projected = area.boundary.map { point ->
                            map.projection.toScreenLocation(latLng(point)).let { it.x to it.y }
                        }
                        val target = terrainAreaCamera(area, map.cameraPosition.zoom, projected, host.width, host.height)
                        if (target != null) {
                            map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(target.latitude, target.longitude), target.zoom))
                            hasCamera = true
                        }
                        target != null
                    }
                } catch (_: Exception) { onFailure("terrain_package_focus_failed"); false }
            }, completed = {})
        }
        layoutLabels()
    }
    private fun addLabel(coordinate: LatLng, label: String, z: Float): Label {
        val metrics = host.resources.displayMetrics
        val bitmap = elevationLabelBitmap(label, metrics.scaledDensity, metrics.density,
            host.width.takeIf { it > 0 } ?: (160 * metrics.density).toInt())
        val icon = BitmapDescriptorFactory.fromBitmap(bitmap)
        val labelMarker = map.addMarker(MarkerOptions().position(coordinate).anchor(0f, 0f)
            .icon(icon).zIndex(z).visible(false))
        return Label(coordinate, labelMarker, bitmap.width, bitmap.height)
    }
    private fun layoutLabels() {
        if (destroyed || host.width <= 0 || host.height <= 0) return
        val density = host.resources.displayMetrics.density
        val occupied = endpoints.mapIndexed { index, endpoint ->
            val point = map.projection.toScreenLocation(endpoint.position)
            ElevationLabelBox(
                point.x - (if (index == 0) 6f else 18f) * density,
                point.y - 20f * density,
                24f * density,
                24f * density,
            )
        }.toMutableList()
        // Keep the full selected readout; secondary endpoint labels yield if space is tight.
        (listOfNotNull(selectionLabel) + endpointLabels).forEach { label ->
            val point = map.projection.toScreenLocation(label.anchor)
            val box = placeElevationLabel(point.x.toFloat(), point.y.toFloat(), label.width.toFloat(),
                label.height.toFloat(), host.width.toFloat(), host.height.toFloat(),
                6f * density, occupied)
            label.marker.isVisible = box != null
            if (box != null) {
                label.marker.position = map.projection.fromScreenLocation(Point(box.left.toInt(), box.top.toInt()))
                occupied += box
            }
        }
    }
    private fun addLines(edges: List<Pair<ElevationSample, ElevationSample>>, window: ElevationWindow?,
        target: MutableList<Polyline>, color: Int, width: Float) {
        val current = state ?: return
        var path = mutableListOf<LatLng>()
        var previous: ElevationSample? = null
        fun flush() {
            if (path.size > 1) {
                val z = if (window == null) 0f else 2f
                target += map.addPolyline(PolylineOptions().addAll(path).width(width + 4f).color(Color.WHITE).zIndex(z))
                target += map.addPolyline(PolylineOptions().addAll(path).width(width).color(color).zIndex(z + 0.1f))
            }
            path = mutableListOf()
        }
        for ((a, b) in edges) {
            if (previous != a) flush()
            fun coordinate(distance: Double): LatLng {
                val length = b.distanceM - a.distanceM
                val t = if (length <= 0) 0.0 else ((distance - a.distanceM) / length).coerceIn(0.0, 1.0)
                // Reduced display edges may skip original samples; interpolate display endpoints only.
                val from = current.geometry.coordinate(a); val to = current.geometry.coordinate(b)
                val lon = ((to.longitude - from.longitude + 540) % 360) - 180
                return LatLng(from.latitude + (to.latitude - from.latitude) * t, ((from.longitude + lon * t + 540) % 360) - 180)
            }
            val from = if (window == null) latLng(current.geometry.coordinate(a)) else coordinate(maxOf(window.startM, a.distanceM))
            val to = if (window == null) latLng(current.geometry.coordinate(b)) else coordinate(minOf(window.endM, b.distanceM))
            if (path.isEmpty()) path.add(from)
            path.add(to); previous = b
        }
        flush()
    }
    private fun latLng(p: AMapDisplayCoordinate) = LatLng(p.latitude, p.longitude)
}
