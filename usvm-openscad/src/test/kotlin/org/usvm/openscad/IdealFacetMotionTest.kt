package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class IdealFacetMotionTest {
    private fun fixed(x: Double) = RealInterval(x, x)
    private val mid = fixed(.5)
    private val depth = RealInterval(.25, .75)
    private val unit = List(3) { fixed(1.0) }
    private val scale = BigDecimal(2).pow(80)
    private val one = BigDecimal.ONE
    private val zero = BigDecimal.ZERO

    private fun cylinder(n: Int, charge: () -> Unit = {}) =
        IdealFacetMotion(n, fixed(1.0), false, null, fixed(0.0), fixed(1.0), charge)

    private fun frame(x: RealInterval, y: RealInterval, z: RealInterval = depth) =
        IdealPrismFrame.original(listOf(x, y, z))

    @Test
    fun exactSignsOnEitherSideOfEachFacetSlope() {
        // Floors of 2^80 tan(pi/n), computed independently at 80 decimal digits
        // by halving from t=1 via t/(1+sqrt(1+t*t)), or 2-sqrt(3) at n=12.
        val floors = mapOf(
            8 to "500753470387389255430907",
            12 to "323930697074873010018955",
            32 to "119068800528554834129941",
            256 to "14836496640906861572245",
        )
        for ((n, floor) in floors) {
            val a = BigDecimal(floor)
            assertEquals(-1, facetSign(a, scale, n) {}, "n=$n below")
            assertEquals(1, facetSign(a + one, scale, n) {}, "n=$n above")
        }
        for (delta in -1..1)
            assertEquals(delta, facetSign(scale + BigDecimal(delta), scale, 4) {})
        assertEquals(-1, facetSign(-one, one, 32) {})
        assertEquals(-1, facetSign(zero, one, 32) {})
        assertEquals(0, facetSign(zero, zero, 32) {})
        assertEquals(1, facetSign(one, zero, 32) {})
    }

    @Test
    fun equalityCanClassifyTheOpenBoxButNotAStrictNeighbourhood() {
        val square = cylinder(4)
        val across = RealInterval(-.125, .125)
        val covered = frame(RealInterval(.75, .875), across)
        val tangent = frame(RealInterval(1.0, 1.125), across)
        for (probe in listOf(covered, tangent))
            assertEquals(BoxRelation.UNKNOWN, square.classify(probe, depth, false))
        assertEquals(BoxRelation.INSIDE, square.classify(covered, depth, true))
        assertEquals(BoxRelation.OUTSIDE, square.classify(tangent, depth, true))
        // Moving only the near edge inward leaves all corners outside.
        val partial = frame(RealInterval(Math.nextDown(1.0), 1.125), across)
        assertEquals(BoxRelation.UNKNOWN, square.classify(partial, depth, true))
        fun at(x: Double, z: Double = .5) =
            square.classify(frame(fixed(x), fixed(0.0), fixed(z)), fixed(z), false)
        assertEquals(BoxRelation.INSIDE, at(0.0))
        assertEquals(BoxRelation.INSIDE, at(Math.nextDown(1.0)))
        assertEquals(BoxRelation.UNKNOWN, at(1.0))
        assertEquals(BoxRelation.OUTSIDE, at(Math.nextUp(1.0)))
        assertEquals(BoxRelation.UNKNOWN, at(.75, 1.0))
        assertEquals(BoxRelation.OUTSIDE, at(.75, Math.nextUp(1.0)))
    }

    @Test
    fun aPermutedReflectedAxisKeepsSubUlpClearance() {
        // Local (x,y,z) = (-.875/7, (3-w)/3, .5). The perturbation
        // of y on either side of .875 is lost if we divide in binary64.
        val square = cylinder(4)
        fun at(w: Double): BoxRelation {
            val probe = frame(fixed(0.0), fixed(w), fixed(.875))
            val local = requireNotNull(probe.inverse(listOf(-2.0, -3.0, 7.0).map(::fixed),
                listOf(1.0, 3.0, 0.0).map(::fixed), null)
                ?.unrotate(listOf(0.0, 90.0, 0.0).map(::fixed)))
            return square.classify(local, mid, false)
        }
        assertEquals(BoxRelation.OUTSIDE, at(Math.nextDown(.375)))
        assertEquals(BoxRelation.UNKNOWN, at(.375))
        assertEquals(BoxRelation.INSIDE, at(Math.nextUp(.375)))
    }

    @Test
    fun theHookCentreAndBothEndsOfTheContactPlateau() {
        val hints = IdealCapHints()
        val world = listOf(RealInterval(-.25, .25), RealInterval(.9, 1.0), RealInterval(4.58, 4.62))
        val probe = requireNotNull(IdealPrismFrame.original(world, hints)
            .inverse(unit, listOf(0.0, 1.2 / 2, 5 - .8 / 2).map(::fixed), null)
            ?.unrotate(listOf(0.0, 90.0, 0.0).map(::fixed)))
        val motion = requireNotNull(RoundedMotion(RealInput("a", RealInterval(-.4, .4))).append("+", .8))
        val size = RealInterval(motion.at(-.4), motion.at(.4))
        val hook = IdealFacetMotion(32, size, true, motion, fixed(-5.0), fixed(5.0)) {}
        assertEquals(BoxRelation.UNKNOWN, hook.classify(probe, world.first(), true))
        assertEquals(IntervalSplitHint("a", -.20000000000000004,
            listOf(-.1999999999999999, .003939656134286651)), hints.split)
    }

    @Test
    fun unsupportedSectorsAndMovingAxesSupplyNoProof() {
        val solid = cylinder(32)
        val x = RealInterval(.8125, .875)
        val y = RealInterval(-.125, .125)
        assertEquals(BoxRelation.INSIDE, solid.classify(frame(x, y), depth, true))
        assertEquals(BoxRelation.UNKNOWN, solid.classify(frame(x, RealInterval(.125, .1875)), depth, true))
        val delta = AffineValue.input("offset", RealInterval(-.001, .001))
        for (i in 0..1) {
            val hints = IdealCapHints()
            val probe = IdealPrismFrame.original(listOf(x, y, depth), hints)
            val offsets = List(3) { if (it == i) delta.bounds else fixed(0.0) }
            val raw = List<Any>(3) { if (it == i) delta else 0 }
            val moved = requireNotNull(probe.inverse(unit, offsets, raw))
            assertEquals(BoxRelation.UNKNOWN, solid.classify(moved, depth, true))
            assertNull(hints.split)
        }
    }

    @Test
    fun anExhaustedBudgetStopsTheFacetComparison() {
        var work = 0
        assertFailsWith<DiagramBudgetExceeded> {
            facetSign(BigDecimal("14836496640906861572245"), scale, 256) {
                if (++work > 4) throw DiagramBudgetExceeded("exact sign")
            }
        }
        assertEquals(5, work)
        val solid = cylinder(32) { throw DiagramBudgetExceeded("facet classification") }
        assertFailsWith<DiagramBudgetExceeded> {
            solid.classify(frame(fixed(.9875), fixed(.125), mid), mid, false)
        }
    }
}
