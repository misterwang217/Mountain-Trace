package com.example.shanji.dev.data.terrain

import com.example.shanji.dev.domain.track.RouteElevationAnalysis
import com.example.shanji.dev.ui.map.terrain.TerrainPackageDescriptor
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.min

/** Coverage of existing WGS84 route geometry, not altitude validity or map viewport coverage. */
internal enum class TerrainRouteCoverage(val label: String) {
    EMPTY("路线无有效坐标"), NONE("不覆盖本路线"), PARTIAL("仅覆盖部分路线"), FULL("范围覆盖整条路线");

    companion object {
        fun classify(descriptor: TerrainPackageDescriptor,route: RouteElevationAnalysis,
            cancelled: () -> Boolean = { false }): TerrainRouteCoverage = classify(listOf(descriptor),route,cancelled)

        /** Every real edge must be covered by the rectangle union, including between samples. */
        fun classify(descriptors: List<TerrainPackageDescriptor>,route: RouteElevationAnalysis,
            cancelled: () -> Boolean = { false }): TerrainRouteCoverage {
            fun check() { if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("terrain_match_cancelled") }
            check()
            require(descriptors.size <= 8) { "Too many terrain packages" }
            if (route.samples.isEmpty()) return EMPTY
            if (descriptors.isEmpty()) return NONE
            var all = true; var any = false
            route.samples.forEachIndexed { index,sample ->
                if (index % 1024 == 0) check()
                val point = sample.coordinate
                var inside = false
                for (descriptor in descriptors) {
                    check()
                    // Only the exact endpoints are equivalent; never round a nearby gap away.
                    val longitudeInside = point.longitudeDeg in descriptor.west..descriptor.east ||
                        (point.longitudeDeg == -180.0 && descriptor.east == 180.0) ||
                        (point.longitudeDeg == 180.0 && descriptor.west == -180.0)
                    inside = inside || (longitudeInside && point.latitudeDeg in descriptor.south..descriptor.north)
                }
                all = all && inside; any = any || inside
            }
            route.edges.forEachIndexed { index,edge ->
                if (index % 1024 == 0) check()
                val a = route.samples[edge.from].coordinate; val b = route.samples[edge.to].coordinate
                // Same shortest-longitude interpolation as RouteElevationAnalysis; never bridge source gaps.
                val dx = ((b.longitudeDeg - a.longitudeDeg + 540) % 360) - 180
                val dy = b.latitudeDeg - a.latitudeDeg
                val intervals = descriptors.flatMap { descriptor ->
                    check()
                    listOf(-360.0,0.0,360.0).mapNotNull { shift ->
                        var lo = 0.0; var hi = 1.0
                        fun clip(origin: Double,delta: Double,lower: Double,upper: Double): Boolean {
                            if (delta == 0.0) return origin in lower..upper
                            val t1 = (lower - origin) / delta; val t2 = (upper - origin) / delta
                            lo = max(lo,min(t1,t2)); hi = min(hi,max(t1,t2))
                            return lo <= hi
                        }
                        if (clip(a.longitudeDeg,dx,descriptor.west + shift,descriptor.east + shift) &&
                            clip(a.latitudeDeg,dy,descriptor.south,descriptor.north)) lo to hi else null
                    }
                }.sortedBy { it.first }
                any = any || intervals.isNotEmpty()
                var end = 0.0
                for ((start,stop) in intervals) {
                    if (start > end) break
                    end = max(end,stop)
                }
                all = all && end >= 1.0
            }
            check()
            return if (all) FULL else if (any) PARTIAL else NONE
        }
    }
}
