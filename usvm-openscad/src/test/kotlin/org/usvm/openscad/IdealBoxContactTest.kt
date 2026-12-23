package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IdealBoxContactTest {
    private fun group(op: String, vararg parts: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), parts.toList())

    private fun cube(length: Any, axis: Int = 2, center: Boolean = false) =
        BoundsNode("cube", listOf("size", "center"),
            listOf(List(3) { if (it == axis) length else 4 }, center), emptyList())

    private fun probe(axis: Int = 2, lo: Double = 1.0, hi: Double = 2.0) =
        IntervalGeometryCheck.Probe(GeometryBox(List(3) {
            if (it == axis) RealInterval(lo, hi) else RealInterval(.25, .75)
        }), BoxRelation.INSIDE)

    private fun check(body: BoundsNode, p: IntervalGeometryCheck.Probe, hint: IntervalSplitHint? = null): Boolean? {
        val hints = mutableListOf<IntervalSplitHint>()
        val result = idealVolumeProbe(listOf(body), p, 10000, emptyMap(), false, onSplit = { hints.add(it) })
        assertEquals(listOfNotNull(hint), hints)
        return result
    }

    private fun verify(body: BoundsNode, p: IntervalGeometryCheck.Probe, contains: Boolean, overlaps: Boolean) {
        assertEquals(contains, check(body, p))
        assertEquals(overlaps, check(body, p.copy(partialOverlap = true)))
        assertEquals(!overlaps, check(body, p.copy(required = BoxRelation.OUTSIDE)))
    }

    @Test
    fun touchingAndAdjacentLengthsOnEveryAxis() {
        for (axis in 0..2) {
            fun part(lo: Double, hi: Double) = group("intersection",
                cube(8), group("union", cube(AffineValue.input("size", RealInterval(lo, hi)), axis)), cube(9))
            val p = probe(axis)
            verify(part(Math.nextDown(1.0), 1.0), p, contains = false, overlaps = false)
            verify(part(Math.nextUp(1.0), Math.nextDown(2.0)), p, contains = false, overlaps = true)
            verify(part(2.0, Math.nextUp(2.0)), p, contains = true, overlaps = true)
            val mixed = part(.5, 2.5)
            assertNull(check(mixed, p, IntervalSplitHint("size", Math.nextDown(2.0))))
            val split = IntervalSplitHint("size", 1.0)
            assertNull(check(mixed, p.copy(partialOverlap = true), split))
            assertNull(check(mixed, p.copy(required = BoxRelation.OUTSIDE), split))
        }
    }

    @Test
    fun fixedLowerFacesAndBothCenteredFacesCountOnlyPositiveVolume() {
        for (axis in 0..2) {
            verify(cube(3), probe(axis, -1.0, 0.0), contains = false, overlaps = false)
            verify(cube(3), probe(axis, -.5, .5), contains = false, overlaps = true)
            verify(cube(3), probe(axis, 0.0, 1.0), contains = true, overlaps = true)
            for (p in listOf(probe(axis), probe(axis, -2.0, -1.0))) {
                verify(cube(2, axis, true), p, contains = false, overlaps = false)
                verify(cube(Math.nextUp(2.0), axis, true), p, contains = false, overlaps = true)
                verify(cube(Math.nextDown(4.0), axis, true), p, contains = false, overlaps = true)
                verify(cube(4, axis, true), p, contains = true, overlaps = true)
                val moving = cube(AffineValue.input("h", RealInterval(1.0, 5.0)), axis, true)
                assertNull(check(moving, p, IntervalSplitHint("h", Math.nextDown(4.0))))
                assertNull(check(moving, p.copy(partialOverlap = true), IntervalSplitHint("h", 2.0)))
            }
        }
    }

    @Test
    fun aSecondUncertainOperandCannotBeIgnored() {
        val varying = cube(AffineValue.input("u", RealInterval(.5, 2.5)))
        val opaque = BoundsNode("linear_extrude", listOf("height"), listOf(3), listOf(group("text")))
        for (other in listOf(varying, opaque)) {
            assertNull(check(group("intersection", cube(4), cube(2), other), probe()))
            assertNull(check(group("difference", cube(2), other), probe()))
            assertNull(check(group("union", cube(1), other), probe().copy(partialOverlap = true)))
        }
        val reflected = BoundsNode("mirror", listOf("v"), listOf(listOf(0, 0, 1)), listOf(varying))
        assertNull(check(reflected, probe(lo = -2.0, hi = -1.0)))
    }

    @Test
    fun aComputedLengthDoesNotIdentifyTheCutInTheInputDomain() {
        val x = AffineValue.input("x", RealInterval(.75, 2.25))
        val two = requireNotNull(AffineValue.of(2))
        val doubled = x.linear("*", two, x.bounds * two.bounds, OrderFacts())
        // The transition is at x = 1, even though x = 2 is also in range.
        assertNull(check(cube(doubled), probe()))
    }

    @Test
    fun aZeroThicknessFaceStillNeedsStrictMembership() {
        val face = probe(lo = 2.0, hi = 2.0)
        assertNull(check(cube(2), face))
        assertNull(check(cube(2), face.copy(partialOverlap = true)))
        assertNull(check(cube(2), face.copy(required = BoxRelation.OUTSIDE)))
    }

    @Test
    fun aSimpleTreeUsesOnlyTheSpareTraversalBudget() {
        val query = IdealSpatialContract("intersects_box", probe().copy(partialOverlap = true))
        fun answer(budget: Int) =
            idealSpatialObservation(listOf(cube(1)), query, budget)["relation"].asString
        assertEquals("undetermined", answer(1))
        assertEquals("violated", answer(1000))
    }
}
