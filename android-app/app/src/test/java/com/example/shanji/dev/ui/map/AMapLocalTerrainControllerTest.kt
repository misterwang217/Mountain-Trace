package com.example.shanji.dev.ui.map

import android.view.View
import com.amap.api.maps.AMap
import com.amap.api.maps.interfaces.IGlOverlayLayer
import com.amap.api.maps.model.TileOverlay
import com.amap.api.maps.model.TileOverlayOptions
import com.amap.api.maps.model.TileProvider
import com.autonavi.amap.mapcore.interfaces.IAMap
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue

/** Real controller/SDK wrappers with interface delegates; no native map engine or device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28],manifest = Config.NONE)
class AMapLocalTerrainControllerTest {
    private class QueuedView : View(RuntimeEnvironment.getApplication()) {
        private val queue = ConcurrentLinkedQueue<Runnable>()
        override fun post(action: Runnable): Boolean { queue.add(action); return true }
        fun drain() { while (true) (queue.poll() ?: return).run() }
    }
    private class Fixture {
        val view = QueuedView()
        val states = mutableListOf<LocalTerrainUiState>()
        var removes = 0
        var removalFails = false
        // Strong reference: TileOverlay itself intentionally holds its delegate weakly.
        val gl = Proxy.newProxyInstance(IGlOverlayLayer::class.java.classLoader,arrayOf(IGlOverlayLayer::class.java)) { _,method,_ ->
            check(method.name == "removeOverlay") { "Unexpected overlay operation: ${method.name}" }
            removes++
            if (removalFails) throw IllegalStateException("test_remove_failed")
            null
        } as IGlOverlayLayer
        // No map method belongs on these failure paths. A null delegate avoids enumerating
        // IAMap's GL signatures, which are absent from this JVM test runtime.
        val map = AMap::class.java.getDeclaredConstructor(IAMap::class.java).apply { isAccessible = true }.newInstance(
            *arrayOfNulls<Any>(1))
        val controller = AMapLocalTerrainController(view,map)
        init {
            set("enabled",true)
            set("report", { state: LocalTerrainUiState -> states.add(state); Unit })
        }
        fun set(name: String,value: Any?) {
            AMapLocalTerrainController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(controller,value)
        }
        fun get(name: String): Any? = AMapLocalTerrainController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(controller)
        fun attach(provider: CompositeTerrainTileProvider) {
            set("provider",provider)
            set("overlay",TileOverlay(gl,TileOverlayOptions(),"test-terrain"))
            AMapLocalTerrainController::class.java.getDeclaredMethod("observeFailures",CompositeTerrainTileProvider::class.java)
                .apply { isAccessible = true }.invoke(controller,provider)
        }
    }
    private fun provider(onClose: () -> Unit) = CompositeTerrainTileProvider(listOf(object : TileProvider {
        override fun getTileWidth() = 256
        override fun getTileHeight() = 256
        override fun getTile(x: Int,y: Int,zoom: Int) = TileProvider.NO_TILE
    }),onClose)

    @Test fun queuedFailureReleasesCurrentLayerOnceAndRetainsRetryState() {
        val f = Fixture(); var closes = 0; val p = provider { closes++ }; f.attach(p)
        f.set("areas",listOf(ElevationTerrainArea("旧地形",listOf(
            AMapDisplayCoordinate(30.0,118.0),AMapDisplayCoordinate(30.0,118.1),
            AMapDisplayCoordinate(30.1,118.1),AMapDisplayCoordinate(30.1,118.0)),ElevationTerrainZoom(11,16))))
        val worker = Thread { p.markFailed() }.apply { start() }
        worker.join(2000); assertFalse(worker.isAlive)
        assertEquals(0,closes) // Tile worker only posts; UI owns removal/close.
        f.view.drain()
        assertEquals(1,closes); assertEquals(1,f.removes)
        assertNull(f.get("provider")); assertNull(f.get("overlay"))
        assertEquals(emptyList<Any>(),f.get("layers"))
        assertEquals(emptyList<Any>(),f.get("areas"))
        assertTrue(f.states.single().areas.isEmpty())
        assertTrue(f.states.single().canRetry); assertTrue(f.states.single().message.contains("绘制失败"))
        f.controller.updateCoverage(); f.view.drain(); f.controller.destroy()
        assertEquals(1,closes); assertEquals(1,f.states.size)
    }
    @Test fun coverageCanReleaseBeforeQueuedFailureWithoutDoubleClosing() {
        val f = Fixture(); var closes = 0; val p = provider { closes++ }; f.attach(p)
        p.markFailed(); f.controller.updateCoverage()
        assertEquals(1,closes); assertTrue(f.states.single().canRetry)
        f.view.drain(); f.controller.destroy()
        assertEquals(1,closes); assertEquals(1,f.removes); assertEquals(1,f.states.size)
    }
    @Test fun oldQueuedFailureCannotRemoveReplacementOrPublishAfterDestroy() {
        val f = Fixture(); var oldCloses = 0; var newCloses = 0
        val old = provider { oldCloses++ }; f.attach(old); old.markFailed()
        // User disables the old layer before its queued failure runs, then a retry is attached.
        f.controller.render(false,1) { f.states.add(it) }
        val next = provider { newCloses++ }; f.attach(next)
        val before = f.states.size; val removes = f.removes
        f.view.drain()
        assertSame(next,f.get("provider")); assertEquals(0,newCloses)
        assertEquals(removes,f.removes); assertEquals(before,f.states.size)
        next.markFailed(); f.controller.destroy(); f.view.drain()
        assertEquals(1,oldCloses); assertEquals(1,newCloses); assertEquals(before,f.states.size)
    }
    @Test fun liveAreaCheckRejectsFailureDisableReloadAndDestroyBeforeUiStateRefresh() {
        val f=Fixture(); val p=provider {}; f.attach(p)
        val area=ElevationTerrainArea("当前地形",listOf(
            AMapDisplayCoordinate(30.0,118.0),AMapDisplayCoordinate(30.0,118.1),
            AMapDisplayCoordinate(30.1,118.1),AMapDisplayCoordinate(30.1,118.0)),ElevationTerrainZoom(11,16))
        f.set("areas",listOf(area))
        assertTrue(f.controller.isAreaLoaded(area))
        // Even before the posted failure is drained, a queued camera action must be refused.
        p.markFailed(); assertFalse(f.controller.isAreaLoaded(area))
        f.view.drain(); assertFalse(f.controller.isAreaLoaded(area))
        val next=provider {}; f.attach(next)
        val reloaded=area.copy(); f.set("areas",listOf(reloaded))
        assertFalse(f.controller.isAreaLoaded(area)); assertTrue(f.controller.isAreaLoaded(reloaded))
        f.controller.render(false,2) {}; assertFalse(f.controller.isAreaLoaded(reloaded))
        f.set("enabled",true); f.attach(provider {}); f.set("areas",listOf(reloaded))
        assertTrue(f.controller.isAreaLoaded(reloaded))
        f.controller.destroy(); assertFalse(f.controller.isAreaLoaded(reloaded))
    }

    @Test fun overlayRemovalFailureStillClosesProviderAndOffersRetry() {
        val f = Fixture(); var closes = 0; val p = provider { closes++ }; f.attach(p)
        f.removalFails = true; p.markFailed(); f.view.drain()
        assertEquals(1,closes); assertNull(f.get("provider")); assertNull(f.get("overlay"))
        assertTrue(f.states.single().canRetry)
        f.controller.destroy(); assertEquals(1,closes)
    }
}
