package org.usvm.openscad

import kotlin.test.Test
import org.usvm.approximation.RealInterval
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SolidZBoundsTest {
    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun assertPlanes(solid: BoundsNode, axis: Int, minLo: Double, minHi: Double, maxLo: Double, maxHi: Double) {
        val (low, high) = assertNotNull(solidAxisBounds(listOf(solid), axis))
        assertTrue(low.lower in minLo - 0.001..minLo && low.upper in minHi..minHi + 0.001)
        assertTrue(high.lower in maxLo - 0.001..maxLo && high.upper in maxHi..maxHi + 0.001)
    }

    @Test
    fun rotationReversesAsymmetricFacetedExtremaAndMovesVariableHeight() {
        val cylinder = node("cylinder", "r" to 4, "h" to RealInterval(7.0, 9.0), "\$fn" to 3)
        val turned = node("rotate", "a" to listOf(0, 90, 0), children = listOf(cylinder))
        // +Y quarter turn maps (x, y, z) to (z, y, -x). X ranges from -2 to +4.
        val y = 2 * StrictMath.sqrt(3.0)
        assertPlanes(turned, 0, 0.0, 0.0, 7.0, 9.0)
        assertPlanes(turned, 1, -y, -y, y, y)
        assertPlanes(turned, 2, -4.0, -4.0, 2.0, 2.0)
    }

    @Test
    fun eulerOrderDistinguishesTranslationsInsideAndOutsideTheRotation() {
        val cube = node("cube", "size" to listOf(2, 4, 6))
        val offset = node("translate", "v" to listOf(1, 2, 3), children = listOf(cube))
        fun rotate(a: Any, child: BoundsNode) = node("rotate", "a" to a, children = listOf(child))
        fun place(child: BoundsNode) = node("translate", "v" to listOf(11, 13, 17), children = listOf(child))
        // X, Y, -Z sends (x, y, z) to (-z, -y, -x). Reversing the order gives (z, y, -x).
        val xyz = place(rotate(listOf(90, 90, -90), offset))
        val zyx = place(rotate(listOf(90, 0, 0), rotate(listOf(0, 90, 0), rotate(-90, offset))))
        assertPlanes(xyz, 0, 2.0, 2.0, 8.0, 8.0)
        assertPlanes(xyz, 1, 7.0, 7.0, 11.0, 11.0)
        assertPlanes(zyx, 0, 14.0, 14.0, 20.0, 20.0)
        assertPlanes(zyx, 1, 15.0, 15.0, 19.0, 19.0)
        for (body in listOf(xyz, zyx)) assertPlanes(body, 2, 14.0, 14.0, 16.0, 16.0)
    }

    @Test
    fun rotationsShareTheTranslationBudgetAndRequireFixedQuarterTurns() {
        val body = node("cube", "size" to 2)
        for (angle in listOf(89.99, RealInterval(0.0, 90.0), listOf(0, 45, 0))) {
            assertNull(solidAxisBounds(listOf(node("rotate", "a" to angle, children = listOf(body))), 0))
        }
        var shape = node("translate", "v" to listOf(2, 0, 0), children = listOf(body))
        repeat(7) { shape = node("rotate", "a" to 90, children = listOf(shape)) }
        assertPlanes(shape, 1, -4.0, -4.0, -2.0, -2.0)
        assertNull(solidAxisBounds(listOf(node("rotate", "a" to 90, children = listOf(shape))), 1))
    }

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
    fun eachPairCanUseItsOwnSeparationAxisButMustKeepAPositiveGap() {
        val cube = node("cube", "size" to 1)
        fun shifted(x: Any, y: Int, z: Int) =
            node("translate", "v" to listOf(x, y, z), children = listOf(cube))
        fun layout(x: Any) = node("union", children = listOf(
            cube, shifted(0, 3, 0), shifted(0, 0, 5), shifted(x, 0, 0)
        ))
        val separated = layout(RealInterval(2.0, 4.0))
        assertPlanes(separated, 0, 0.0, 0.0, 3.0, 5.0)
        assertPlanes(separated, 1, 0.0, 0.0, 4.0, 4.0)
        assertPlanes(separated, 2, 0.0, 0.0, 6.0, 6.0)
        // The first and last cubes touch, lie inside the guard band, or
        // cross in the interior of an interval with two separated endpoints.
        for (x in listOf(1.0, 1.0005, RealInterval(-2.0, 2.0))) {
            for (axis in 0..2) assertNull(solidAxisBounds(listOf(layout(x)), axis))
        }
    }

    @Test
    fun pairBudgetIsSharedAcrossUnionsButNotChargedForCommonAxisSeparation() {
        val cube = node("cube", "size" to 0.25)
        fun grid(count: Int, columns: Int, z: Int) = node("union", children = List(count) { index ->
            val offset = listOf((index % columns) * 0.5, (index / columns) * 0.5, z)
            node("translate", "v" to offset, children = listOf(cube))
        })
        // 64 choose 2 plus 65 choose 2 is exactly 4096. Z separates the layers.
        val lower = grid(64, 8, 0)
        assertNotNull(solidAxisBounds(listOf(lower, grid(65, 8, 1)), 2))
        assertNull(solidAxisBounds(listOf(lower, grid(66, 8, 1)), 2))
        assertNull(solidAxisBounds(listOf(grid(100, 10, 0)), 2))
        assertPlanes(grid(100, 100, 0), 0, 0.0, 0.0, 49.75, 49.75)
    }

    @Test
    fun rejectsPossibleContactAndEnclosesFacetedHorizontalExtrema() {
        val cube = node("cube", "size" to 1)
        val move = node("translate", "v" to listOf(RealInterval(0.9, 3.0), 0, 0), children = listOf(cube))
        for (axis in 0..2) assertNull(solidAxisBounds(listOf(cube, move), axis))
        val cylinder = node("cylinder", "r" to 2, "h" to 1, "\$fn" to 5)
        for (axis in 0..1) assertNotNull(solidAxisBounds(listOf(cylinder), axis))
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
    fun ringBoundsMatchEnumeratedVertices() {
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
                val (lo, hi) = assertNotNull(solidAxisBounds(listOf(solid), axis % 3))
                assertTrue(points.minOf { it[axis] } in lo.lower..lo.upper)
                assertTrue(points.maxOf { it[axis] } in hi.lower..hi.upper)
            }
        }
    }

    @Test
    fun facetedCylinderFacetLimit() {
        for (n in 255..257) {
            val cylinder = node("cylinder", "r" to 10, "\$fn" to n)
            val planes = solidAxisBounds(listOf(cylinder), 0)
            if (n > 256) assertNull(planes) else {
                val (low, high) = assertNotNull(planes)
                val expected = if (n == 256) -10.0 else -10 * StrictMath.cos(Math.PI / 255)
                assertTrue(expected in low.lower..low.upper && 10.0 in high.lower..high.upper)
            }
        }
    }

    @Test
    fun declinesUnresolvedTessellationAndProfiles() {
        val square = node("square", "size" to 2)
        for (solid in listOf(node("sphere"), node("sphere", "\$fn" to 4.5),
            node("sphere", "r" to 0.1, "\$fn" to 16), node("sphere", "r" to 2, "d" to 4, "\$fn" to 8),
            node("linear_extrude", "height" to 2, children = listOf(square, square)),
            node("linear_extrude", "height" to 2, children = listOf(node("square", "size" to 0))))) {
            assertNull(solidAxisBounds(listOf(solid), 2))
        }
        val prism = node("linear_extrude", "height" to 2, children = listOf(square))
        assertNotNull(solidAxisBounds(listOf(prism), 2))
        assertNotNull(solidAxisBounds(listOf(node("sphere", "\$fn" to 8)), 2))
    }
}
