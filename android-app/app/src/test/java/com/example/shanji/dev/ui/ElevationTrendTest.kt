package com.example.shanji.dev.ui

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class ElevationTrendTest {
    private fun variation(points: List<ElevationDisplayPoint>) = points.zipWithNext().sumOf { (a,b) -> abs(b.heightM-a.heightM) }

    @Test fun longOverviewSuppressesSmallTeethButRetainsMountainTrendAndSource() {
        val source = List(1001) { i ->
            val distance = i * 20.0
            ElevationDisplayPoint(distance, 100.0 + 300.0 * sin(Math.PI * i / 1000.0) + if (i % 2 == 0) 2.0 else -2.0)
        }
        val copy = source.toList()
        val trend = elevationTrendPaths(source, 20_000.0).single()
        assertTrue(trend.size <= 96)
        assertTrue(variation(trend) < variation(source) / 3)
        assertTrue(trend.maxOf { it.heightM } > 390.0)
        assertTrue(trend.all { it.heightM in source.minOf { it.heightM }..source.maxOf { it.heightM } })
        assertEquals(source.first(), trend.first())
        assertEquals(source.last(), trend.last())
        assertEquals(copy, source)
    }

    @Test fun distanceScaleMakesZoomRevealLocalDetailAndNotSamplingDensity() {
        val source = List(201) { i -> ElevationDisplayPoint(i.toDouble(), if (i in 98..102) 10.0 else 0.0) }
        val overview = elevationTrendPaths(source, 2000.0).single()
        val detail = elevationTrendPaths(source, 200.0).single()
        assertTrue(overview.maxOf { it.heightM } < detail.maxOf { it.heightM })
        val dense = source.zipWithNext().flatMap { (a,b) -> listOf(a, ElevationDisplayPoint((a.distanceM+b.distanceM)/2, (a.heightM+b.heightM)/2)) } + source.last()
        val denseTrend = elevationTrendPaths(dense, 200.0).single()
        assertEquals(detail.size, denseTrend.size)
        detail.zip(denseTrend).forEach { (a,b) -> assertEquals(a.heightM,b.heightM,1e-9) }
    }

    @Test fun gapsDuplicatesAndInvalidPointsNeverGetBridged() {
        val a = ElevationDisplayPoint(0.0, 0.0); val b = ElevationDisplayPoint(10.0, 1.0)
        val runs = elevationTrendPaths(listOf(a,b,ElevationDisplayPoint(10.0,100.0),
            ElevationDisplayPoint(20.0,101.0),ElevationDisplayPoint(25.0,Double.NaN),ElevationDisplayPoint(30.0,200.0)), 100.0)
        assertEquals(3, runs.size)
        assertEquals(listOf(a,b), runs[0])
        assertTrue(runs.all { run -> run.zipWithNext().all { (a,b) -> b.distanceM > a.distanceM } })
        assertTrue(elevationTrendPaths(emptyList(), 0.0).isEmpty())
        assertEquals(listOf(listOf(a)), elevationTrendPaths(listOf(a), 0.0))
    }

    @Test fun cubicHasNoInventedPeaksOrOvershootEvenAcrossSharpReversals() {
        val points = listOf(0.0,100.0,101.0,-50.0,-50.0,200.0).mapIndexed { i,z -> ElevationDisplayPoint(i*i.toDouble()+i,z) }
        val segments = elevationDisplayCubics(points)
        assertEquals(points.size-1, segments.size)
        for (c in segments) for (step in 0..100) {
            val t = step / 100.0; val u = 1-t
            val z = u*u*u*c.from.heightM + 3*u*u*t*c.control1.heightM + 3*u*t*t*c.control2.heightM + t*t*t*c.to.heightM
            assertTrue(z >= minOf(c.from.heightM,c.to.heightM)-1e-9)
            assertTrue(z <= maxOf(c.from.heightM,c.to.heightM)+1e-9)
        }
    }

    @Test fun flatAndLinearRoutesStayFlatAndSmoothWithoutInventedRelief() {
        val flat = List(101) { ElevationDisplayPoint(it.toDouble(), 500.0) }
        assertTrue(elevationTrendPaths(flat,100.0).single().all { abs(it.heightM-500.0)<1e-9 })
        assertTrue(elevationDisplayCubics(flat).all { it.control1.heightM==500.0 && it.control2.heightM==500.0 })
        val linear = List(101) { ElevationDisplayPoint(it.toDouble(), it.toDouble()) }
        val smooth = elevationTrendPaths(linear,100.0).single()
        assertTrue(smooth.zipWithNext().all { (a,b) -> b.heightM>=a.heightM })
    }
}
