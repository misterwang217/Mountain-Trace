package com.example.shanji.dev.ui.map

import com.amap.api.maps.model.LatLng
import com.example.shanji.dev.ui.map.terrain.LocalTerrainTileProvider
import com.example.shanji.dev.ui.map.terrain.TerrainPackageCatalog
import com.example.shanji.dev.ui.map.terrain.TerrainPackageDescriptor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class TerrainPackageContractTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun manifest() = JSONObject(context.assets.open("terrain/synthetic-demo/manifest.json").use { it.readBytes().toString(Charsets.UTF_8) })
    private fun catalog() = JSONObject(context.assets.open("terrain/catalog.json").use { it.readBytes().toString(Charsets.UTF_8) })
    private fun parse(value: JSONObject) = TerrainPackageDescriptor.parse("terrain/synthetic-demo", value.toString().toByteArray(Charsets.UTF_8))
    private fun reject(action: () -> Unit) {
        try { action() } catch (_: IllegalArgumentException) { return }
        fail("Invalid package must fail without falling back to apparently valid data")
    }
    @Test fun bundledCatalogSelectsAndPinsTheMatchingPackage() {
        val descriptor = TerrainPackageCatalog.loadDefault(context)
        assertEquals("synthetic-demo", descriptor.id)
        assertEquals("合成地形示例", descriptor.name)
        assertTrue(descriptor.attribution.contains("Synthetic demo terrain"))
        assertEquals(catalog().getJSONArray("packages").getJSONObject(0).getString("manifestSha256"), descriptor.manifestSha256)
    }
    @Test fun rejectsIncompatibleCoordinatesContourSpacingAndMissingProvenance() {
        for ((key, value) in listOf("crs" to "EPSG:3857", "pixelReference" to "point",
            "contourIntervalM" to 50, "contourRendering" to "baked", "minZoom" to 10,
            "sourceKind" to "unknown", "attribution" to "", "sourceSha256" to "bad")) {
            reject { parse(manifest().put(key, value)) }
        }
        reject { parse(manifest().put("bounds", JSONObject().put("west", 120).put("east", 118).put("south", 30).put("north", 31))) }
    }
    @Test fun rejectsExcessiveOrCoercedImageDimensionsBeforeDecoding() {
        for (value in listOf<Any>(2049, -1, 1012.5, "1012")) reject { parse(manifest().put("width", value)) }
        reject { parse(manifest().put("height", 2049)) }
        reject { parse(manifest().put("schema", 2.1)) }
        reject { parse(manifest().put("contourPaths", 5001)) }
    }
    @Test fun rejectsAmbiguousCatalogPathsAndChangedManifestInsteadOfSkippingEntries() {
        fun read(value: JSONObject) = TerrainPackageCatalog.readDefault(context,value.toString().toByteArray(Charsets.UTF_8))
        reject { read(catalog().put("defaultPackageId", "absent")) }
        reject { read(catalog().also { it.getJSONArray("packages").put(JSONObject(it.getJSONArray("packages").getJSONObject(0).toString())) }) }
        reject { read(catalog().also { it.getJSONArray("packages").getJSONObject(0).put("directory", "terrain/../synthetic-demo") }) }
        reject { read(catalog().also { it.getJSONArray("packages").getJSONObject(0).put("manifestSha256", "0".repeat(64)) }) }
        reject { read(catalog().put("packages", JSONArray())) }
    }
    @Test fun corruptedImageHashStopsBeforeAnyCoordinateConversion() {
        var conversions = 0
        reject {
            LocalTerrainTileProvider(context, parse(manifest().put("hillshadeSha256", "0".repeat(64)))) { lon, lat ->
                conversions++; LatLng(lat,lon)
            }
        }
        assertEquals(0, conversions)
    }
    @Test fun imageHeaderMismatchStopsBeforeAnyCoordinateConversion() {
        var conversions = 0
        reject {
            LocalTerrainTileProvider(context, parse(manifest().put("width", 1024))) { lon, lat ->
                conversions++; LatLng(lat,lon)
            }
        }
        assertEquals(0, conversions)
    }
}
