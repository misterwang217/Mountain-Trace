package com.example.shanji.dev.ui.map

import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.TileProvider
import com.example.shanji.dev.ui.map.terrain.LocalTerrainTileProvider
import com.example.shanji.dev.ui.map.terrain.TerrainCoverage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import com.example.shanji.dev.ui.map.terrain.TerrainPackageCatalog

/** Uses the packaged synthetic terrain and renderer; a deterministic projector replaces the SDK boundary only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LocalTerrainTileProviderTest {
    private fun provider() = LocalTerrainTileProvider(RuntimeEnvironment.getApplication(), "terrain/synthetic-demo") { lon, lat ->
        LatLng(lat + .002, lon + .004)
    }

    @Test fun packagedDataPreparesAndCoverageUsesConvertedCoordinates() {
        val provider = provider()
        try {
            assertEquals(TerrainCoverage.State.FULL, provider.coverage(arrayOf(
                LatLng(44.992, -140.006), LatLng(44.992, -139.996),
                LatLng(45.002, -139.996), LatLng(45.002, -140.006)), 14f))
            assertEquals(TerrainCoverage.State.OUTSIDE, provider.coverage(arrayOf(
                LatLng(46.0, -141.1), LatLng(46.0, -141.0),
                LatLng(46.1, -141.0), LatLng(46.1, -141.1)), 14f))
            assertEquals(TerrainCoverage.State.OUTSIDE, provider.coverage(arrayOf(
                LatLng(44.95, 179.8), LatLng(44.95, -179.8),
                LatLng(45.05, -179.8), LatLng(45.05, 179.8)), 14f))
            assertTrue(provider.attribution.contains("Synthetic demo terrain"))
            assertFalse(provider.hasFailed())
        } finally { provider.close() }
    }

    @Test fun exposedBoundaryUsesExistingConvertedMeshAndReturnsIndependentArrays() {
        val p = provider()
        try {
            val first=p.displayBoundary()
            assertEquals(0,first.size % 4)
            assertTrue(first.size >= 32)
            assertEquals(p.descriptor.north + .002,first.first().latitude,1e-10)
            assertEquals(p.descriptor.west + .004,first.first().longitude,1e-10)
            assertTrue(first.all { it.latitude >= p.descriptor.south + .002 - 1e-10 &&
                it.latitude <= p.descriptor.north + .002 + 1e-10 &&
                it.longitude >= p.descriptor.west + .004 - 1e-10 && it.longitude <= p.descriptor.east + .004 + 1e-10 })
            first[0]=LatLng(0.0,0.0)
            assertNotEquals(first[0],p.displayBoundary()[0])
        } finally { p.close() }
    }

    @Test fun outsideZoomAndClosedRequestsDoNotGenerateTiles() {
        val provider = provider()
        try {
            assertSame(TileProvider.NO_TILE, provider.getTile(0, 0, 14))
            assertSame(TileProvider.NO_TILE, provider.getTile(0, 0, 17))
            provider.close()
            assertSame(TileProvider.NO_TILE, provider.getTile(1820, 5893, 14))
            provider.close() // Safe when disposal follows an explicit disable.
        } finally { provider.close() }
    }

    @Test fun missingPackageFailsBeforeCoordinateConversion() {
        var conversions = 0
        try {
            LocalTerrainTileProvider(RuntimeEnvironment.getApplication(), "terrain/missing") { lon, lat ->
                conversions++; LatLng(lat, lon)
            }
            fail("Missing data must not produce an apparently ready layer")
        } catch (_: IOException) { assertEquals(0, conversions) }
    }

    @Test fun alreadyCancelledPreparationDoesNotConvertAnyCoordinates() {
        val descriptor = TerrainPackageCatalog.loadDefault(RuntimeEnvironment.getApplication())
        var conversions = 0
        try {
            LocalTerrainTileProvider(RuntimeEnvironment.getApplication(),descriptor,
                { lon,lat -> conversions++; LatLng(lat,lon) }, { true })
            fail("Cancelled preparation must not return a provider")
        } catch (_: CancellationException) { assertEquals(0,conversions) }
    }

    @Test fun coroutineCancellationStopsTheSynchronousMeshWork() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val descriptor = TerrainPackageCatalog.loadDefault(context)
        val parent = Job()
        val conversions = AtomicInteger()
        val stopped = AtomicBoolean(false)
        val returned = AtomicBoolean(false)
        val worker = CoroutineScope(parent + Dispatchers.Default).launch {
            val preparationContext = currentCoroutineContext()
            try {
                val result = LocalTerrainTileProvider(context,descriptor, { lon,lat ->
                    if (conversions.incrementAndGet() == 100) parent.cancel()
                    LatLng(lat + .002,lon + .004)
                }, { !preparationContext.isActive })
                returned.set(true); result.close()
            } catch (_: CancellationException) { stopped.set(true) }
        }
        withTimeout(10000) { worker.join() }
        parent.cancel()
        assertTrue(stopped.get()); assertFalse(returned.get())
        assertTrue("Cancelled mesh must stop at a nearby cell checkpoint",conversions.get() in 100..104)
    }

    @Test fun cancellationInsideContourPreparationDoesNotFinishTheRemainingCrop() {
        val context = RuntimeEnvironment.getApplication()
        val descriptor = TerrainPackageCatalog.loadDefault(context)
        var conversions = 0
        try {
            LocalTerrainTileProvider(context,descriptor, { lon,lat ->
                conversions++; LatLng(lat + .002,lon + .004)
            }, { conversions >= 1000 })
            fail("Cancelled contour preparation must not return a provider")
        } catch (_: CancellationException) {
            assertTrue("Contour cancellation must be checked within the current point batch", conversions in 1000..1064)
        }
    }
}
