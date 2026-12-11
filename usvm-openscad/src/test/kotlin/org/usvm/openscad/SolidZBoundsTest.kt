package org.usvm.openscad

import kotlin.test.Test
import org.usvm.approximation.RealInterval
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SolidZBoundsTest {
    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    @Test
    fun boundsEncloseAttainedEndPlanesOfSeparatedTranslatedSolids() {
        val height = RealInterval(4.0, 6.0)
        val cube = node("cube", "size" to listOf(1, 1, height), "center" to true)
        val cylinder = node("cylinder", "h" to height, "r" to 3, "\$fn" to 32)
        val raised = node("translate", "v" to listOf(1, 0, 10), children = listOf(cylinder))
        val (low, high) = assertNotNull(solidAxisBounds(listOf(node("union", children = listOf(raised, cube))), 2))
        assertTrue(low.lower in -3.001..-3.0 && low.upper in -2.0..-1.999)
        assertTrue(high.lower in 13.999..14.0 && high.upper in 16.0..16.001)
    }

    @Test
    fun aHorizontalArrayProvidesAttainedBoundsOnEveryAxis() {
        val cube = node("cube", "size" to listOf(1, RealInterval(2.0, 3.0), 4), "center" to true)
        val move = node("translate", "v" to listOf(RealInterval(2.0, 3.0), -2, 1), children = listOf(cube))
        val arranged = listOf(move, cube)
        // Translation along X separates the cubes for every value of the parameters.
        // The highest Z and the lowest Y are on the translated copy.
        val expected = listOf(
            listOf(-0.5, -0.5, 2.5, 3.5),
            listOf(-3.5, -3.0, 1.0, 1.5),
            listOf(-2.0, -2.0, 3.0, 3.0)
        )
        expected.forEachIndexed { axis, (minLo, minHi, maxLo, maxHi) ->
            val (minimum, maximum) = assertNotNull(solidAxisBounds(arranged, axis))
            assertTrue(minimum.lower in minLo - 0.001..minLo && minimum.upper in minHi..minHi + 0.001)
            assertTrue(maximum.lower in maxLo - 0.001..maxLo && maximum.upper in maxHi..maxHi + 0.001)
        }
    }

    @Test
    fun rejectsPossibleContactAndUnsupportedFacetedHorizontalExtrema() {
        val cube = node("cube", "size" to 1)
        val move = node("translate", "v" to listOf(RealInterval(0.9, 3.0), 0, 0), children = listOf(cube))
        for (axis in 0..2) assertNull(solidAxisBounds(listOf(cube, move), axis))
        val cylinder = node("cylinder", "r" to 2, "h" to 1, "\$fn" to 5)
        for (axis in 0..1) assertNull(solidAxisBounds(listOf(cylinder), axis))
    }

    @Test
    fun rejectsCollapseUnknownTopologyAndAmbiguousRadii() {
        val lower = node("cube", "size" to 1)
        val touching = node("translate", "v" to listOf(1, 1, 1), children = listOf(lower))
        for (roots in listOf(listOf(lower, touching), listOf(node("cube", "size" to RealInterval(-1.0, 3.0))),
            listOf(node("translate", "v" to listOf(15000, 0, 0), children = listOf(lower))),
            listOf(node("cylinder", "r" to 5, "d" to 7, "\$fn" to 32)))) {
            assertNull(solidAxisBounds(roots, 2))
        }
    }

    @Test
    fun hybridRingBoundsMatchEnumeratedVertices() {
        for (n in 3..64) {
            val rings = (n + 1) / 2
            val sphere = node("sphere", "d" to 6, "\$fn" to n)
            val cylinder = node("cylinder", "r1" to 3, "r2" to 4, "h" to 5, "\$fn" to n)
            val points = (0 until rings).flatMap { i ->
                val theta = Math.PI * (i + 0.5) / rings
                (0 until n).map { j ->
                    val phi = 2 * Math.PI * j / n
                    val radius = 3 * StrictMath.sin(theta)
                    listOf(radius * StrictMath.cos(phi), radius * StrictMath.sin(phi), 3 * StrictMath.cos(theta),
                        4 * StrictMath.cos(phi), 4 * StrictMath.sin(phi))
                }
            }
            for (axis in 0..4) {
                val solid = if (axis < 3) sphere else cylinder
                val (lo, hi) = assertNotNull(solidAxisBounds(listOf(solid), axis % 3, hybrid = true))
                assertTrue(points.minOf { it[axis] } in lo.lower..lo.upper)
                assertTrue(points.maxOf { it[axis] } in hi.lower..hi.upper)
            }
        }
    }

    @Test
    fun hybridCylinderFacetLimit() {
        for (n in 255..257) {
            val cylinder = node("cylinder", "r" to 10, "\$fn" to n)
            val planes = solidAxisBounds(listOf(cylinder), 0, hybrid = true)
            if (n > 256) assertNull(planes) else {
                val (low, high) = assertNotNull(planes)
                val expected = if (n == 256) -10.0 else -10 * StrictMath.cos(Math.PI / 255)
                assertTrue(expected in low.lower..low.upper && 10.0 in high.lower..high.upper)
            }
        }
    }

    @Test
    fun hybridDeclinesUnresolvedTessellationAndProfiles() {
        val square = node("square", "size" to 2)
        for (solid in listOf(node("sphere"), node("sphere", "\$fn" to 4.5),
            node("sphere", "r" to 0.1, "\$fn" to 16), node("sphere", "r" to 2, "d" to 4, "\$fn" to 8),
            node("linear_extrude", "height" to 2, children = listOf(square, square)),
            node("linear_extrude", "height" to 2, children = listOf(node("square", "size" to 0))))) {
            assertNull(solidAxisBounds(listOf(solid), 2, hybrid = true))
        }
        val prism = node("linear_extrude", "height" to 2, children = listOf(square))
        assertNull(solidAxisBounds(listOf(prism), 2))
        assertNull(solidAxisBounds(listOf(node("sphere", "\$fn" to 8)), 2))
    }
}
