package com.example.shanji.dev.ui.map

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.amap.api.maps.model.Tile
import com.amap.api.maps.model.TileProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28],manifest = Config.NONE)
class CompositeTerrainTileProviderTest {
    private fun image(first: Int,second: Int): Tile {
        val pixels = IntArray(256*256); pixels[0] = first; pixels[1] = second
        val bitmap = Bitmap.createBitmap(pixels,256,256,Bitmap.Config.ARGB_8888)
        try {
            val output = ByteArrayOutputStream(); assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,output))
            return Tile(256,256,output.toByteArray())
        } finally { bitmap.recycle() }
    }
    private fun layer(tile: Tile,read: () -> Unit = {}): TileProvider = object : TileProvider {
        override fun getTileWidth() = 256
        override fun getTileHeight() = 256
        override fun getTile(x: Int,y: Int,zoom: Int): Tile { read(); return tile }
    }
    @Test fun overlapUsesFirstNontransparentPixelWithoutAlphaOverDarkening() {
        val red = 0x64ff0000; val blue = 0xc80000ff.toInt()
        val provider = CompositeTerrainTileProvider(listOf(layer(image(red,0)),layer(image(blue,blue)))) {}
        try {
            val tile = provider.getTile(1,1,14); assertNotSame(TileProvider.NO_TILE,tile)
            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(tile.data,0,tile.data.size))
            try { assertEquals(red,bitmap.getPixel(0,0)); assertEquals(blue,bitmap.getPixel(1,0)) }
            finally { bitmap.recycle() }
        } finally { provider.close() }
    }
    @Test fun singleLayerPassesThroughAndEmptyOrTransparentLayersStayEmpty() {
        val tile = image(0xffff0000.toInt(),0)
        val single = CompositeTerrainTileProvider(listOf(layer(tile))) {}
        assertSame(tile,single.getTile(1,1,14)); single.close()
        val empty = CompositeTerrainTileProvider(listOf(layer(TileProvider.NO_TILE),layer(image(0,0)))) {}
        assertSame(TileProvider.NO_TILE,empty.getTile(1,1,14)); empty.close()
    }
    @Test fun invalidTileFailsTheWholeGroupOnceAndSubsequentReadsStop() {
        var reads = 0; var failures = 0
        val provider = CompositeTerrainTileProvider(listOf(layer(Tile(1,1,byteArrayOf(1))) { reads++ },layer(TileProvider.NO_TILE))) {}
        provider.setFailureListener { failures++ }
        assertSame(TileProvider.NO_TILE,provider.getTile(1,1,14)); assertTrue(provider.hasFailed())
        assertSame(TileProvider.NO_TILE,provider.getTile(1,1,14))
        assertEquals(1,failures); assertEquals(1,reads); provider.close()
    }
    @Test fun closeReleasesOwnedLayersOnlyOnceAndNeverReadsAfterClose() {
        var reads = 0; var closes = 0
        val provider = CompositeTerrainTileProvider(listOf(layer(TileProvider.NO_TILE) { reads++ })) { closes++ }
        provider.close(); provider.close()
        assertSame(TileProvider.NO_TILE,provider.getTile(1,1,14)); assertEquals(0,reads); assertEquals(1,closes)
    }
}
