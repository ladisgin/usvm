package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IntervalMinkowskiTest {
    private val kernel = GeometryExecution(100, 1) { _, _ -> error("Unexpected render during interval proof") }

    private fun node(name: String, vararg args: Pair<String, Any>, children: List<Any> = emptyList()) =
        kernel.node(listOf(name, args.map { it.first }, args.map { it.second }, children))

    private val cube = node("cube", "size" to listOf(RealInterval(4.0, 8.0), 6, RealInterval(3.0, 4.0)))
    private val cylinder = node("cylinder", "h" to RealInterval(4.0, 5.0), "r" to 2, "\$fn" to 24)
    private fun sum(children: List<Any>) = node("minkowski", children = children)
    private fun check(shape: List<Any>, kind: String, low: String, high: String) =
        kernel.check(listOf("""{"kind":"$kind","min":[$low],"max":[$high]}""", shape))

    @Test
    fun bothOrdersExtendAboveEitherOperandAndRespectTheOuterEnvelope() {
        for (operands in listOf(cube + cylinder, cylinder + cube)) {
            val body = sum(operands)
            assertTrue(check(body, "contains_box", "1,1,5.5", "2,2,6.5"))
            assertTrue(check(body, "disjoint_box", "1,1,9.5", "2,2,10"))
            assertTrue(check(body, "disjoint_box", "10.5,1,1", "11,2,2"))
        }
        assertEquals(6, kernel.boxChecks)
        assertEquals(0, kernel.evaluations)
    }

    @Test
    fun changingWidthOrHeightCannotBeReplacedByItsMaximum() {
        val body = sum(cube + cylinder)
        // Z extent varies from 7 to 9. The positive X extreme varies from 6 to 10.
        for (kind in listOf("contains_box", "disjoint_box")) {
            assertFailsWith<IntervalRefinement> { check(body, kind, "1,1,7.4", "2,2,7.6") }
            assertFailsWith<IntervalRefinement> { check(body, kind, "6.5,1,1", "7,2,2") }
        }
    }

    @Test
    fun theBoundingRectangleDoesNotFillTheRoundedCorner() {
        val body = sum(cube + cylinder)
        // Relative to (0,0), the near corner lies inside the inscribed disk,
        // the far one outside radius 2. Both corners lie within the outer bounds.
        for (kind in listOf("contains_box", "disjoint_box")) {
            assertFailsWith<IntervalRefinement> { check(body, kind, "-1.9,-1.9,1", "-1.2,-1.2,2") }
        }
    }

    @Test
    fun centeredOperandsRoundTheCornerAndAddBothHalfHeights() {
        val block = node("cube", "size" to listOf(4, 6, RealInterval(3.0, 4.0)), "center" to true)
        val disk = node("cylinder", "h" to RealInterval(4.0, 5.0), "d" to 4, "center" to true, "\$fn" to 256)
        val body = sum(block + disk)
        // The corner arc is centered at (-2,-3). Its radius is 2, and the minimum combined half-height is 3.5.
        assertTrue(check(body, "contains_box", "-3.2,-4.2,-3.3", "-3.1,-4.1,3.3"))
        assertTrue(check(body, "disjoint_box", "-3.7,-4.7,-3.3", "-3.6,-4.6,3.3"))
        assertTrue(check(body, "disjoint_box", "-1,-1,-5", "1,1,-4.6"))
        assertFailsWith<IntervalRefinement> { check(body, "contains_box", "-1,-1,-4.1", "1,1,-3.9") }
    }

    @Test
    fun oddRingsHaveDistinctWesternSupportsAndObliqueFacets() {
        fun body(n: Int) = sum(cube + node("cylinder", "h" to 4, "r" to 2, "\$fn" to n))
        // Both polygons have a vertex at (2,0). Their western edges are at -1 and -1.618...
        assertTrue(check(body(3), "disjoint_box", "-1.55,1,1", "-1.45,2,2"))
        assertTrue(check(body(5), "contains_box", "-1.55,1,1", "-1.45,2,2"))
        assertTrue(check(body(3), "contains_box", "-0.9,1,1", "-0.8,2,2"))
        assertTrue(check(body(5), "disjoint_box", "-1.8,1,1", "-1.7,2,2"))
        // Both probes are inside the radius-2 disk, but the second lies beyond the pentagon's southwest edge.
        assertTrue(check(body(5), "contains_box", "-1.2,-1.2,1", "-1.1,-1.1,2"))
        assertTrue(check(body(5), "disjoint_box", "-1.35,-1.45,1", "-1.3,-1.4,2"))
    }

    @Test
    fun aFrustumUsesTheSmallerRingForInclusionAndTheLargerForExclusion() {
        val body = sum(cube + node("cylinder", "h" to 4, "r1" to 1, "r2" to 3, "\$fn" to 24))
        assertTrue(check(body, "contains_box", "-0.8,1,0.2", "-0.7,2,6.8"))
        assertTrue(check(body, "disjoint_box", "-3.2,1,0.2", "-3.1,2,6.8"))
        for (kind in listOf("contains_box", "disjoint_box")) {
            assertFailsWith<IntervalRefinement> { check(body, kind, "-2.1,1,0.2", "-1.9,2,6.8") }
        }
    }

    @Test
    fun aSumOfTwoCubesKeepsTheExistingEnvelopeBudget() {
        // One visit for the unsupported root, then three visits for the outer envelope.
        val small = GeometryExecution(4, 1) { _, _ -> error("Unexpected render for separated cubes") }
        fun block(size: Any) = small.node(listOf("cube", listOf("size"), listOf(size), emptyList<Any>()))
        val cubes = block(listOf(RealInterval(2.0, 3.0), 2, 2)) + block(2)
        val sum = small.node(listOf("minkowski", emptyList<Any>(), emptyList<Any>(), cubes))
        val remote = """{"kind":"disjoint_box","min":[20,20,20],"max":[21,21,21]}"""
        assertTrue(small.check(listOf(remote, sum)))
        assertEquals(0, small.evaluations)
    }

    @Test
    fun eachOccurrenceChargesBothOperandsEvenIfTheNodesAreInterned() {
        val body = sum(cube + cylinder).single()
        assertEquals(3, kernel.nodeCount)
        assertTrue(check(List(33) { body }, "contains_box", "1,1,1", "2,2,2"))
        assertFailsWith<DiagramBudgetExceeded> {
            check(List(34) { body }, "contains_box", "1,1,1", "2,2,2")
        }
    }

    @Test
    fun emptyOrCompositeOperandsAndNoncompactPathsCannotCertifyInclusion() {
        for (body in listOf(
            sum(cube + node("cylinder", "h" to 0, "r" to 2, "\$fn" to 24)),
            sum(cube + node("cylinder", "h" to 4, "d" to 0, "\$fn" to 24)),
            sum(cube + node("cylinder", "h" to 4, "r1" to 0, "r2" to 2, "\$fn" to 24)),
            sum(cube + node("union")),
            sum(cube + node("translate", "v" to listOf(1, 0, 0), children = cylinder)),
            sum(cube + cylinder + cylinder),
            node("scale", "v" to listOf(2, 1, 1), children = sum(cube + cylinder)),
            node("translate", "v" to listOf(250, 0, 0), children = sum(cube + cylinder)),
        )) {
            assertFailsWith<UnsupportedOperationException> { check(body, "contains_box", "1,1,1", "2,2,2") }
        }
        assertEquals(0, kernel.evaluations)
    }

    @Test
    fun invalidDimensionsAndUnresolvedFacetsCannotCertifyTheCore() {
        for (operands in listOf(
            node("cube", "size" to listOf(4, RealInterval(-1.0, 6.0), 3)) + cylinder,
            cube + node("cylinder", "h" to 4, "r" to RealInterval(0.0, 2.0), "\$fn" to 24),
            cube + node("cylinder", "h" to 4, "r" to 2, "\$fn" to RealInterval(12.0, 24.0)),
        )) {
            assertFailsWith<UnsupportedOperationException> {
                check(sum(operands), "contains_box", "1,1,1", "2,2,2")
            }
        }
        assertEquals(0, kernel.evaluations)
    }
}
