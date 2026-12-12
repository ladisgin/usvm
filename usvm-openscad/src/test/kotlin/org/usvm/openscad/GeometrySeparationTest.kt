package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeometrySeparationTest {
    @Test
    fun axisExtremaMatchTheVerticesForEverySupportedFacetCount() {
        val radius = RealInterval(10.0, 12.0)
        for (n in 3..256) {
            val (minX, maxY) = radialExtrema(radius, n)
            val angles = (0 until n).map { 2 * Math.PI * it / n }
            val west = angles.minOf { StrictMath.cos(it) }
            val north = angles.maxOf { StrictMath.sin(it) }
            assertEquals(12 * west, minX.lower, 1e-12)
            assertEquals(10 * west, minX.upper, 1e-12)
            assertEquals(10 * north, maxY.lower, 1e-12)
            assertEquals(12 * north, maxY.upper, 1e-12)
        }
    }

    @Test
    fun probeAxesSeparateWideBoxesFromTheTriangleButPreserveVertexContact() {
        val height = RealInterval(3.0, 4.0)
        fun classify(y: RealInterval, facets: Int = 3, radius: Any = 10) = classifyGeometry(
            "cylinder", listOf("h", "r", "\$fn"), listOf(height, radius, facets), 0,
            GeometryBox(listOf(RealInterval(-8.0, 8.0), y, RealInterval(1.0, 2.0)))
        ) { _, _ -> error("unexpected cylinder child") }

        val outside = RealInterval(9.0, 9.5)
        assertEquals(BoxRelation.OUTSIDE, classify(outside))
        assertEquals(BoxRelation.OUTSIDE, classify(-outside))
        val vertex = 5 * StrictMath.sqrt(3.0)
        for (start in listOf(8.0, vertex, vertex + 0.005)) {
            val near = RealInterval(start, 9.5)
            assertEquals(BoxRelation.UNKNOWN, classify(near))
            assertEquals(BoxRelation.UNKNOWN, classify(-near))
        }
        assertEquals(BoxRelation.UNKNOWN, classify(outside, facets = 4))
        assertEquals(BoxRelation.UNKNOWN, classify(outside, radius = RealInterval(10.0, 11.0)))
    }

    private val cube = BoundsNode("cube", listOf("size"), listOf(2), emptyList())

    @Test
    fun provingTheFirstClauseCannotHideAFailingSecondProbe() {
        val overlap = """{"kind":"contains_box","min":[0.5,0.5,0.5],"max":[2.5,1.5,1.5]}"""
        val occupied = """{"kind":"disjoint_box","min":[0.5,0.5,0.5],"max":[1,1,1]}"""
        val contract = """{"kind":"all","checks":[$overlap,$occupied]}"""
        for (limit in listOf(9, 12)) {
            val engine = GeometryExecution(limit, 1, hybrid = true) { _, query ->
                assertEquals(contract, query)
                false
            }
            val part = engine.node(listOf("cube", listOf("size"), listOf(2), emptyList<Any>()))
            val moved = engine.node(listOf("translate", listOf("v"), listOf(listOf(1, 0, 0)), part))
            assertFalse(engine.check(listOf(contract, part + moved)))
            assertEquals(if (limit == 9) 1 else 0, engine.geometryFallbacks)
        }
    }

    private fun shifted(x: Any, vararg children: BoundsNode) =
        BoundsNode("translate", listOf("v"), listOf(listOf(x, 0, 0)), children.toList())

    @Test
    fun rotateTheLocalGapBeforeAddingTheParentShift() {
        val group = shifted(RealInterval(0.0, 2.0), cube, shifted(3, cube))
        val turned = BoundsNode("rotate", listOf("a"), listOf(-90), listOf(group))
        val roots = listOf(shifted(10, turned))
        val x = assertNotNull(solidAxisBounds(roots, 0))
        assertTrue(IntervalGeometryCheck.AxisBounds(0, 10.0, 12.0, 0.001).check(x))
        val (low, high) = assertNotNull(solidAxisBounds(roots, 1))
        assertTrue(low.lower in -7.001..-7.0 && low.upper in -5.0..-4.999)
        assertTrue(high.lower in -2.001..-2.0 && high.upper in 0.0..0.001)
    }

    @Test
    fun sharedShiftPreservesTheGapAndMovesTheAttainedOuterPlanes() {
        val group = shifted(RealInterval(0.0, 2.0), cube, shifted(3, cube))
        val z = assertNotNull(solidAxisBounds(listOf(group), 2))
        assertTrue(IntervalGeometryCheck.AxisBounds(2, 0.0, 2.0, 0.001).check(z))
        assertFalse(IntervalGeometryCheck.AxisBounds(2, 0.0, 2.1, 0.001).check(z))
        val (low, high) = assertNotNull(solidAxisBounds(listOf(group), 0))
        assertTrue(low.lower in -0.001..0.0 && low.upper in 2.0..2.001)
        assertTrue(high.lower in 4.999..5.0 && high.upper in 7.0..7.001)
        // A separate sibling may meet the moving group at its right endpoint.
        assertNull(solidAxisBounds(listOf(group, shifted(7, cube)), 2))
    }

    @Test
    fun aCommonShiftDoesNotBypassLocalContactOrAccumulatedTravelGuards() {
        for (distance in listOf(2.0, 2.0005, RealInterval(1.0, 3.0))) {
            val group = shifted(RealInterval(0.0, 2.0), cube, shifted(distance, cube))
            assertNull(solidAxisBounds(listOf(group), 2))
        }
        // In local coordinates both children fit. The second cube can reach X=65.
        val far = shifted(RealInterval(58.0, 60.0), cube, shifted(3, cube))
        assertNull(solidAxisBounds(listOf(far), 2))
    }
}
