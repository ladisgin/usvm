package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RevolutionSectionTest {
    private fun node(op: String, labels: List<*> = emptyList<String>(), values: List<*> = emptyList<Any>(),
                     vararg children: BoundsNode) = BoundsNode(op, labels, values, children.toList())

    private fun revolve(points: List<List<Any>>, width: Any = 12, shift: Any = -6, angle: Int = 360): BoundsNode {
        val polygon = node("polygon", listOf(null), listOf(points))
        val mask = node("square", listOf(null, "center"), listOf(listOf(width, 20), true))
        val translation = node("translate", listOf(null), listOf(listOf(shift, 0)), mask)
        val grouped = node("union", children = arrayOf(node("union"), translation))
        return node("rotate_extrude", listOf("\$fn", "angle"), listOf(24, angle),
            node("difference", children = arrayOf(polygon, grouped)))
    }

    @Test
    fun sectionRetainsMovingExtremaAndIgnoresTinyEdgesAwayFromTheSection() {
        val r = AffineValue.input("r", RealInterval(4.0, 9.0))
        val w = r.linear("*", AffineValue.of(2)!!, RealInterval(8.0, 18.0), OrderFacts()) as AffineValue
        // Independent perturbations at a near-duplicate corner prevent deduplication of that corner.
        val e = AffineValue.input("cornerX", RealInterval(3.999999, 4.000001))
        val face = listOf(listOf(-4, r), listOf(4, r), listOf(e, r), listOf(5, 0), listOf(0, r.negated()), listOf(-5, 0))
        val (low, high) = assertNotNull(clippedRevolutionSupports(revolve(face, w, r.negated())))
        assertEquals(r.negated().coefficients, low.coefficients)
        assertEquals(r.coefficients, high.coefficients)
        assertNull(low.motion)
        assertNull(high.motion)
        assertTrue(low.error.toDouble() < 0.0001 && high.error.toDouble() < 0.0001)
        for (x in listOf(4.0, 6.5, 9.0)) {
            assertTrue(-x in low.bounds.lower..low.bounds.upper)
            assertTrue(x in high.bounds.lower..high.bounds.upper)
        }
    }

    @Test
    fun doesNotPromoteTheRemovedHighCornerToANarrowAttainedBound() {
        val face = listOf(listOf(-5, 10), listOf(5, 0), listOf(5, -8), listOf(-5, -8))
        // Clipping x<0 cuts the sloping roof at y=5, far below its old high vertex.
        val (_, high) = assertNotNull(clippedRevolutionSupports(revolve(face)))
        assertTrue(5.0 in high.bounds.lower..high.bounds.upper)
    }

    @Test
    fun rejectsEmptyAndMultipleCrossingsPartialSweepsAndUncertainEdgeChoices() {
        val box = listOf(listOf(-4, 3), listOf(4, 3), listOf(4, -3), listOf(-4, -3))
        assertNull(clippedRevolutionSupports(revolve(box, 20, 0)))
        assertNull(clippedRevolutionSupports(revolve(box, angle = 180)))
        val comb = listOf(listOf(-4,3),listOf(4,3),listOf(4,1),listOf(-1,1),
            listOf(-1,-1),listOf(4,-1),listOf(4,-3),listOf(-4,-3))
        assertNull(clippedRevolutionSupports(revolve(comb)))
        val uncertain = AffineValue.input("s", RealInterval(-1.0, 1.0))
        assertNull(clippedRevolutionSupports(revolve(listOf(listOf(uncertain, 3), *box.drop(1).toTypedArray()))))
    }
}
