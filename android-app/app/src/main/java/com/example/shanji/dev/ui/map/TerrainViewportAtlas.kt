package com.example.shanji.dev.ui.map

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import com.amap.api.maps.AMap
import com.amap.api.maps.model.*
import kotlinx.coroutines.*
import kotlin.math.*

/** Already-displayed Mercator tiles; no second WGS84/GCJ conversion. */
internal data class TerrainAtlasWindow(val left: Int, val top: Int, val right: Int, val bottom: Int, val zoom: Int) {
    val columns get() = right - left + 1
    val rows get() = bottom - top + 1
    fun contains(other: TerrainAtlasWindow) = zoom == other.zoom && left <= other.left && right >= other.right &&
        top <= other.top && bottom >= other.bottom
    fun padded(): TerrainAtlasWindow {
        val last = (1 shl zoom) - 1
        val px = if (columns <= 2) 1 else 0
        val py = if (rows <= 2) 1 else 0
        return copy(left = max(0, left - px), right = min(last, right + px),
            top = max(0, top - py), bottom = min(last, bottom + py))
    }
    fun corner(x: Int, y: Int): LatLng {
        val count = (1 shl zoom).toDouble()
        return LatLng(Math.toDegrees(atan(sinh(PI * (1 - 2 * y / count)))), x / count * 360 - 180)
    }
    companion object {
        fun visible(corners: List<AMapDisplayCoordinate>, zoom: Float): TerrainAtlasWindow? {
            if (!zoom.isFinite() || zoom < 11 || zoom > 16 || corners.size != 4) return null
            if (corners.any { !it.latitude.isFinite() || !it.longitude.isFinite() ||
                    abs(it.latitude) > 85.05112878 || it.longitude !in -180.0..180.0 }) return null
            val z = floor(zoom.toDouble()).toInt()
            val count = (1 shl z).toDouble()
            val xs = corners.map { (it.longitude + 180) / 360 * count }
            if (xs.max() - xs.min() > count / 2) return null // Let the original tile engine handle wrapping.
            val ys = corners.map { (1 - ln(tan(PI / 4 + Math.toRadians(it.latitude) / 2)) / PI) / 2 * count }
            val last = count.toInt() - 1
            fun cell(value: Double) = floor(value).toInt().coerceIn(0, last)
            val window = TerrainAtlasWindow(cell(xs.min()), cell(ys.min()), cell(Math.nextDown(xs.max())),
                cell(Math.nextDown(ys.max())), z)
            return window.takeIf { it.columns in 1..4 && it.rows in 1..4 }
        }
    }
}

/** At most 1024x1024; missing tiles stay transparent and RGBA is never stacked twice. */
internal fun renderTerrainAtlas(provider: TileProvider, window: TerrainAtlasWindow, checkActive: () -> Unit): Bitmap? {
    require(window.columns in 1..4 && window.rows in 1..4)
    val result = Bitmap.createBitmap(window.columns * 256, window.rows * 256, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(result)
        var present = false
        for (y in window.top..window.bottom) for (x in window.left..window.right) {
            checkActive()
            val tile = provider.getTile(x, y, window.zoom)
            val bytes = tile.data ?: continue
            require(tile.width == 256 && tile.height == 256)
            val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            try {
                require(image.width == 256 && image.height == 256)
                canvas.drawBitmap(image, (x - window.left) * 256f, (y - window.top) * 256f, null)
                present = true
            } finally { image.recycle() }
        }
        checkActive()
        if (present) return result
        result.recycle()
        return null
    } catch (error: Throwable) {
        result.recycle()
        throw error
    }
}

internal class TerrainAtlasFrame(val visible: (Boolean) -> Unit, val close: () -> Unit)

/** A bounded current-view image avoids the SDK's internal seams between textured tiles. */
internal class TerrainViewportAtlas(
    private val scope: CoroutineScope,
    private val attach: (Bitmap, TerrainAtlasWindow) -> TerrainAtlasFrame,
    private val onChanged: () -> Unit,
) {
    private var job: Job? = null
    private var generation = 0L
    private var pending: Pair<TileProvider, TerrainAtlasWindow>? = null
    private var rejected: Pair<TileProvider, TerrainAtlasWindow>? = null
    private var owner: TileProvider? = null
    private var window: TerrainAtlasWindow? = null
    private var frame: TerrainAtlasFrame? = null

    fun update(provider: TileProvider, corners: List<AMapDisplayCoordinate>, zoom: Float): Boolean {
        val visible = TerrainAtlasWindow.visible(corners, zoom)
        if (visible == null) { clear(); return false }
        if (owner === provider && window?.contains(visible) == true && frame != null) {
            if (pending != null) { ++generation; job?.cancel(); pending = null }
            frame?.visible?.invoke(true)
            return true
        }
        frame?.visible?.invoke(false)
        val wanted = provider to visible.padded()
        if (pending == wanted || rejected == wanted) return false
        job?.cancel()
        val ticket = ++generation
        pending = wanted
        job = scope.launch {
            var bitmap: Bitmap? = null
            var next: TerrainAtlasFrame? = null
            try {
                withContext(Dispatchers.Default) {
                    val context = currentCoroutineContext()
                    bitmap = renderTerrainAtlas(provider, wanted.second) { context.ensureActive() }
                }
                ensureActive()
                if (ticket != generation) return@launch
                val image = bitmap
                if (image == null) { rejected = wanted; return@launch }
                next = attach(image, wanted.second)
                dispose(frame)
                frame = next; next = null; owner = provider; window = wanted.second
                rejected = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (ticket == generation) rejected = wanted
                android.util.Log.w("ShanjiTerrain", "Atlas fallback: ${error.javaClass.simpleName}")
            } finally {
                dispose(next)
                bitmap?.recycle()
                if (ticket == generation) { pending = null; onChanged() }
            }
        }
        return false
    }

    fun clear() {
        ++generation; job?.cancel(); job = null; pending = null; rejected = null
        val old = frame; frame = null; owner = null; window = null
        dispose(old)
    }

    private fun dispose(value: TerrainAtlasFrame?) {
        try { value?.close?.invoke() }
        catch (error: Exception) { android.util.Log.w("ShanjiTerrain", "Atlas close: ${error.javaClass.simpleName}") }
    }

    companion object {
        fun forMap(map: AMap, scope: CoroutineScope, onChanged: () -> Unit) = TerrainViewportAtlas(scope, { bitmap, area ->
            val descriptor = BitmapDescriptorFactory.fromBitmap(bitmap)
            try {
                val overlay = checkNotNull(map.addGroundOverlay(GroundOverlayOptions().image(descriptor)
                    .positionFromBounds(LatLngBounds(area.corner(area.left, area.bottom + 1),
                        area.corner(area.right + 1, area.top))).zIndex(-10f)))
                TerrainAtlasFrame({ overlay.isVisible = it }, {
                    try { overlay.remove() } finally { descriptor.recycle() }
                })
            } catch (error: Throwable) { descriptor.recycle(); throw error }
        }, onChanged)
    }
}
