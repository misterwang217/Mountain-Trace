package com.example.shanji.dev.ui.map

import android.graphics.Bitmap
import com.amap.api.maps.model.Tile
import com.amap.api.maps.model.TileProvider
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerrainViewportAtlasTest {
    private fun corners(offset: Double = 0.0) = listOf(
        AMapDisplayCoordinate(.001, offset - .001), AMapDisplayCoordinate(.001, offset + .001),
        AMapDisplayCoordinate(-.001, offset + .001), AMapDisplayCoordinate(-.001, offset - .001))
    private fun bytes(): ByteArray {
        val b = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        return try {
            b.eraseColor(0x5064503a)
            ByteArrayOutputStream().use { out -> b.compress(Bitmap.CompressFormat.PNG, 100, out); out.toByteArray() }
        } finally { b.recycle() }
    }
    private fun provider(block: (Int, Int, Int) -> Tile): TileProvider = object : TileProvider {
        override fun getTileWidth() = 256
        override fun getTileHeight() = 256
        override fun getTile(x: Int, y: Int, zoom: Int) = block(x, y, zoom)
    }
    private suspend fun await(atlas: TerrainViewportAtlas) {
        (TerrainViewportAtlas::class.java.getDeclaredField("job").apply { isAccessible = true }.get(atlas) as Job?)?.join()
    }

    @Test fun boundedPaddingAndDisplayCoordinatesDoNotShiftGeography() {
        val visible = checkNotNull(TerrainAtlasWindow.visible(corners(), 13.35f))
        assertEquals(TerrainAtlasWindow(4095,4095,4096,4096,13), visible)
        val padded = visible.padded()
        assertEquals(4, padded.columns); assertEquals(4, padded.rows)
        assertTrue(padded.contains(visible))
        assertEquals(0.0, visible.corner(4096,4096).latitude, 1e-10)
        assertEquals(0.0, visible.corner(4096,4096).longitude, 1e-10)
        assertFalse(padded.contains(visible.copy(zoom = 14)))
    }
    @Test fun unsupportedWideOrWrappingViewsFallBackWithoutLargeAllocation() {
        assertNull(TerrainAtlasWindow.visible(corners(), 10.9f))
        assertNull(TerrainAtlasWindow.visible(corners(), 16.1f))
        assertNull(TerrainAtlasWindow.visible(corners(), Float.NaN))
        assertNull(TerrainAtlasWindow.visible(listOf(AMapDisplayCoordinate(1.0,-1.0), AMapDisplayCoordinate(1.0,1.0),
            AMapDisplayCoordinate(-1.0,1.0), AMapDisplayCoordinate(-1.0,-1.0)), 13f))
        assertNull(TerrainAtlasWindow.visible(listOf(AMapDisplayCoordinate(.01,179.99), AMapDisplayCoordinate(.01,-179.99),
            AMapDisplayCoordinate(-.01,-179.99), AMapDisplayCoordinate(-.01,179.99)), 13f))
        val edge = checkNotNull(TerrainAtlasWindow.visible(listOf(AMapDisplayCoordinate(85.0,179.99),
            AMapDisplayCoordinate(85.0,180.0), AMapDisplayCoordinate(84.999,180.0), AMapDisplayCoordinate(84.999,179.99)),11f))
        assertTrue(edge.padded().right < 2048)
    }
    @Test fun atlasKeepsMissingTilesTransparentAndDoesNotDoubleAlpha() {
        val data = bytes()
        val p = provider { x,_,_ -> if (x == 1) TileProvider.NO_TILE else Tile(256,256,data) }
        val image = checkNotNull(renderTerrainAtlas(p,TerrainAtlasWindow(0,0,1,0,13)) {})
        try {
            assertEquals(512,image.width); assertEquals(256,image.height)
            assertEquals(80,image.getPixel(100,100) ushr 24)
            assertEquals(0,image.getPixel(300,100) ushr 24)
        } finally { image.recycle() }
    }
    @Test fun cancelledAssemblyStopsBeforeReadingAllTiles() {
        val data = bytes(); var calls = 0
        val p = provider { _,_,_ -> calls++; Tile(256,256,data) }
        try {
            renderTerrainAtlas(p,TerrainAtlasWindow(0,0,3,3,13)) { if (calls == 2) throw CancellationException() }
            fail("Cancelled rendering must stop")
        } catch (_: CancellationException) { assertEquals(2,calls) }
    }
    @Test fun completedFrameIsReusedThenClosedAcrossPanZoomAndClear() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val data = bytes(); val p = provider { _,_,_ -> Tile(256,256,data) }
        var attaches = 0; var closes = 0
        val atlas = TerrainViewportAtlas(scope,{ _,area ->
            assertTrue(area.columns <= 4 && area.rows <= 4)
            attaches++; TerrainAtlasFrame({}, { closes++ })
        },{})
        try {
            assertFalse(atlas.update(p,corners(),13.35f)); await(atlas)
            assertTrue(atlas.update(p,corners(),13.35f)); assertEquals(1,attaches)
            assertFalse(atlas.update(p,corners(1.0),13.35f)); await(atlas)
            assertEquals(2,attaches); assertEquals(1,closes)
            assertFalse(atlas.update(p,corners(1.0),14f)); await(atlas)
            assertEquals(3,attaches); assertEquals(2,closes)
            atlas.clear(); atlas.clear(); assertEquals(3,closes)
        } finally { atlas.clear(); scope.cancel() }
    }
    @Test fun clearingBlockedOldWorkPreventsStaleFrameAttachment() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        var attaches = 0
        val p = provider { _,_,_ -> entered.countDown(); check(release.await(10,TimeUnit.SECONDS)); TileProvider.NO_TILE }
        val atlas = TerrainViewportAtlas(scope,{ _,_ -> attaches++; TerrainAtlasFrame({}, {}) },{})
        try {
            atlas.update(p,corners(),13f)
            assertTrue(entered.await(10,TimeUnit.SECONDS))
            val old = TerrainViewportAtlas::class.java.getDeclaredField("job").apply { isAccessible = true }.get(atlas) as Job
            atlas.clear(); release.countDown(); old.join()
            assertEquals(0,attaches)
        } finally { release.countDown(); atlas.clear(); scope.cancel() }
    }
    @Test fun failedAttachmentFallsBackAndDoesNotRetrySameWindowContinuously() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val data = bytes(); var attaches = 0
        val p = provider { _,_,_ -> Tile(256,256,data) }
        val atlas = TerrainViewportAtlas(scope,{ _,_ -> attaches++; error("synthetic SDK failure") },{})
        try {
            assertFalse(atlas.update(p,corners(),13f)); await(atlas)
            assertFalse(atlas.update(p,corners(),13f)); assertEquals(1,attaches)
        } finally { atlas.clear(); scope.cancel() }
    }
}
