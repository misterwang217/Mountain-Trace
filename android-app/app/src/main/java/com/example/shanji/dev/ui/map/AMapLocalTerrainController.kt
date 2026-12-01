package com.example.shanji.dev.ui.map

import android.view.View
import com.amap.api.maps.AMap
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.TileOverlay
import com.amap.api.maps.model.TileOverlayOptions
import com.example.shanji.dev.domain.track.Wgs84Coordinate
import com.example.shanji.dev.ui.map.terrain.LocalTerrainTileProvider
import com.example.shanji.dev.ui.map.terrain.TerrainCoverage
import com.example.shanji.dev.data.terrain.TerrainPackageStore
import kotlinx.coroutines.*

internal data class LocalTerrainUiState(val message: String, val canRetry: Boolean = false,
    val packageName: String? = null, val attribution: String? = null,
    val zoomRange: ElevationTerrainZoom? = null, val areas: List<ElevationTerrainArea> = emptyList(),
    val visibleInViewport: Boolean = false)

/** Optional read-only display layer. Never changes the camera, selection or route data. */
internal class AMapLocalTerrainController(private val host: View, private val map: AMap) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var provider: CompositeTerrainTileProvider? = null
    private var layers: List<LocalTerrainTileProvider> = emptyList()
    private var overlay: TileOverlay? = null
    private var areas: List<ElevationTerrainArea> = emptyList()
    private var enabled = false
    private var retryId = -1
    private var destroyed = false
    private var report: (LocalTerrainUiState) -> Unit = {}
    private var lastState: LocalTerrainUiState? = null
    private val atlas = TerrainViewportAtlas.forMap(map, scope) { updateCoverage() }

    fun render(nextEnabled: Boolean, nextRetryId: Int, onState: (LocalTerrainUiState) -> Unit) {
        report = onState
        if (destroyed) return
        if (enabled == nextEnabled && retryId == nextRetryId) return
        enabled = nextEnabled; retryId = nextRetryId
        job?.cancel(); releaseLayer()
        if (!enabled) { publish(LocalTerrainUiState("本地地形已关闭。")); return }
        publish(LocalTerrainUiState("正在加载本地地形样例…"))
        job = scope.launch {
            var pending: CompositeTerrainTileProvider? = null
            val preparing = mutableListOf<LocalTerrainTileProvider>()
            val preparingAreas = mutableListOf<ElevationTerrainArea>()
            try {
                withContext(Dispatchers.Default) {
                    val sources = TerrainPackageStore(host.context.applicationContext).selectedSources()
                    val preparationContext = currentCoroutineContext()
                    sources.forEach { source ->
                        ensureActive()
                        preparing += LocalTerrainTileProvider(source.descriptor, { lon, lat ->
                            val point = AMapCoordinateAdapter.convert(host.context.applicationContext, Wgs84Coordinate(lat, lon))
                            LatLng(point.latitude, point.longitude)
                        }, { !preparationContext.isActive },source.reader)
                    }
                    preparing.forEach { layer ->
                        preparingAreas += ElevationTerrainArea(layer.descriptor.name,
                            layer.displayBoundary().map { AMapDisplayCoordinate(it.latitude, it.longitude) },
                            ElevationTerrainZoom(layer.descriptor.minZoom, layer.descriptor.maxZoom))
                    }
                    val owned = preparing.toList()
                    pending = CompositeTerrainTileProvider(owned) {
                        owned.forEach { layer ->
                            try { layer.close() } catch (error: Exception) {
                                android.util.Log.e("ShanjiTerrain", "Layer close failed: ${error.javaClass.simpleName}")
                            }
                        }
                    }.also { combined -> owned.forEach { it.setFailureListener { combined.markFailed() } } }
                }
                ensureActive()
                val prepared = checkNotNull(pending)
                provider = prepared; layers = preparing.toList(); areas = preparingAreas.toList(); preparing.clear(); pending = null
                observeFailures(prepared)
                // Keep base-map place names above terrain shading, contours and height labels.
                map.setMapTextZIndex(100)
                overlay = map.addTileOverlay(TileOverlayOptions().tileProvider(prepared)
                    .memoryCacheEnabled(true).diskCacheEnabled(false).zIndex(-10f))
                checkNotNull(overlay)
                updateCoverage()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                // A cancelled old read may fail after a retry has already attached a new layer.
                ensureActive()
                releaseLayer()
                publish(LocalTerrainUiState("地形加载失败，保留普通地图；可重试。", true))
            } finally {
                pending?.close()
                preparing.forEach { it.close() }
            }
        }
    }

    /** Called by the existing elevation camera listener; does not replace that listener. */
    fun updateCoverage() {
        if (destroyed || !enabled) return
        val current = provider ?: return
        if (current.hasFailed()) {
            onLayerFailure(current); return
        }
        try {
            val region = map.projection.visibleRegion
            val corners = arrayOf(region.nearLeft, region.nearRight, region.farRight, region.farLeft)
            val states = layers.map { it.coverage(corners,map.cameraPosition.zoom) }
            val visible = states.any { it == TerrainCoverage.State.FULL || it == TerrainCoverage.State.PARTIAL }
            val atlasVisible = if (visible) atlas.update(current,
                corners.map { AMapDisplayCoordinate(it.latitude, it.longitude) }, map.cameraPosition.zoom)
                else { atlas.clear(); false }
            overlay?.isVisible = visible && !atlasVisible
            val message = when {
                states.any { it == TerrainCoverage.State.FULL } -> "当前视野在至少一个地形包的范围内。"
                visible -> "当前视野与所选地形相交，未覆盖部分保留普通地图。"
                states.all { it == TerrainCoverage.State.UNSUPPORTED_ZOOM } -> "本地地形支持11–16级缩放，当前显示普通地图。"
                else -> "当前视野暂无所选地形数据，显示普通地图。"
            }
            publish(LocalTerrainUiState(message, visibleInViewport = visible))
        } catch (_: Exception) {
            atlas.clear()
            overlay?.isVisible = false
            publish(LocalTerrainUiState("暂无法判断地形覆盖范围，保留普通地图；可重试。", true))
        }
    }
    internal fun isAreaLoaded(area: ElevationTerrainArea): Boolean =
        !destroyed && enabled && provider?.hasFailed() == false && areas.any { it === area }

    private fun observeFailures(prepared: CompositeTerrainTileProvider) {
        prepared.setFailureListener { host.post { onLayerFailure(prepared) } }
    }
    /** Runs on the UI thread after the tile callback returns; stale failures cannot close a retry. */
    private fun onLayerFailure(expected: CompositeTerrainTileProvider) {
        if (destroyed || provider !== expected) return
        releaseLayer()
        publish(LocalTerrainUiState("地形绘制失败，保留普通地图；可重试。", true))
    }
    private fun publish(state: LocalTerrainUiState) {
        val minimum = layers.maxOfOrNull { it.descriptor.minZoom }
        val maximum = layers.minOfOrNull { it.descriptor.maxZoom }
        val next = state.copy(areas = areas, packageName = layers.takeIf { it.isNotEmpty() }?.joinToString("、") { it.descriptor.name },
            attribution = layers.map { it.attribution }.distinct().takeIf { it.isNotEmpty() }?.joinToString("\n"),
            zoomRange = if (minimum != null && maximum != null && minimum <= maximum) ElevationTerrainZoom(minimum, maximum) else null)
        if (!destroyed && next != lastState) { lastState = next; report(next) }
    }
    private fun releaseLayer() {
        atlas.clear()
        try { overlay?.remove() } catch (error: Exception) {
            android.util.Log.e("ShanjiTerrain", "Overlay removal failed: ${error.javaClass.simpleName}")
        } finally { overlay = null; provider?.close(); provider = null; layers = emptyList(); areas = emptyList() }
    }
    fun destroy() {
        if (destroyed) return
        destroyed = true; scope.cancel(); releaseLayer(); report = {}
    }
}
