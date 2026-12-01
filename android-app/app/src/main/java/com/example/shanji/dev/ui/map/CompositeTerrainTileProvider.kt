package com.example.shanji.dev.ui.map

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.amap.api.maps.model.Tile
import com.amap.api.maps.model.TileProvider
import java.io.ByteArrayOutputStream

/** Ordered first-nontransparent-pixel selection, never alpha-over stacking of the same terrain. */
internal class CompositeTerrainTileProvider(private val layers: List<TileProvider>,private val onClose: () -> Unit) : TileProvider {
    init { require(layers.size in 1..8) }
    @Volatile private var failed = false
    @Volatile private var closed = false
    private var failure: (() -> Unit)? = null
    fun hasFailed() = failed
    fun setFailureListener(listener: () -> Unit) { failure = listener }
    fun markFailed() { if (!failed) { failed = true; failure?.invoke() } }
    @Synchronized fun close() { if (!closed) { closed = true; failure = null; onClose() } }
    override fun getTileWidth() = 256
    override fun getTileHeight() = 256
    @Synchronized override fun getTile(x: Int,y: Int,zoom: Int): Tile {
        if (closed || failed) return TileProvider.NO_TILE
        try {
            if (layers.size == 1) {
                val tile = layers.single().getTile(x,y,zoom)
                return if (failed) TileProvider.NO_TILE else tile
            }
            val pixels = IntArray(256 * 256); val incoming = IntArray(pixels.size)
            var present = false
            for (layer in layers) {
                val tile = layer.getTile(x,y,zoom)
                if (failed) return TileProvider.NO_TILE
                if (tile === TileProvider.NO_TILE) continue
                val data = tile.data ?: continue
                require(tile.width == 256 && tile.height == 256 && data.size <= 1024 * 1024)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data,0,data.size,bounds)
                require(bounds.outWidth == 256 && bounds.outHeight == 256)
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(data,0,data.size))
                try { bitmap.getPixels(incoming,0,256,0,0,256,256) } finally { bitmap.recycle() }
                for (index in pixels.indices) {
                    if ((pixels[index] ushr 24) == 0 && (incoming[index] ushr 24) != 0) {
                        pixels[index] = incoming[index]; present = true
                    }
                }
            }
            if (!present) return TileProvider.NO_TILE
            val bitmap = Bitmap.createBitmap(pixels,256,256,Bitmap.Config.ARGB_8888)
            try {
                val output = ByteArrayOutputStream()
                check(bitmap.compress(Bitmap.CompressFormat.PNG,100,output))
                return Tile(256,256,output.toByteArray())
            } finally { bitmap.recycle() }
        } catch (_: RuntimeException) { markFailed(); return TileProvider.NO_TILE }
    }
}
