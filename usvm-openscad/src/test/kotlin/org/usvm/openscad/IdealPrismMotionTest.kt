package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class IdealPrismMotionTest {
    private fun fixed(x: Double) = RealInterval(x, x)
    private fun point(x: Double, y: Double) = listOf(fixed(x), fixed(y))
    private val zero = BigDecimal.ZERO
    private val one = BigDecimal.ONE
    private val origin = List(3) { fixed(0.0) }
    private val unit = List(3) { fixed(1.0) }
    private val triangle = listOf(point(0.0, 0.0), point(1.0, 0.0), point(0.0, 1.0))

    private fun prism(points: List<VolumeAxes> = triangle, charge: () -> Unit = {}) =
        IdealPrismMotion(points, fixed(0.0), fixed(1.0), charge)

    @Test
    fun signsSurviveAllEulerOrdersAndNegativeScales() {
        for (x in -2..1) for (y in -2..1) for (z in -2..1) {
            val turns = listOf(x, y, z)
            val local = mutableListOf(2.0, -3.0, 5.0)
            for (i in turns.indices) {
                val j = (i + 1) % 3
                val k = (i + 2) % 3
                repeat(Math.floorMod(turns[i], 4)) {
                    val u = local[j]
                    local[j] = -local[k]
                    local[k] = u
                }
            }
            val scale = listOf(-3.5, 7.0, -.25)
            val shift = listOf(.25, -1.5, 3.0)
            val world = local.indices.map { fixed(local[it] * scale[it] + shift[it]) }
            val frame = requireNotNull(IdealPrismFrame.original(world)
                .inverse(scale.map(::fixed), shift.map(::fixed), null)
                ?.unrotate(turns.map { fixed(it * 90.0) }))
            assertEquals(0, frame.side(one, zero, BigDecimal(-2)))
            assertEquals(0, frame.side(zero, one, BigDecimal(3)))
            assertEquals(-1, frame.side(one, one, zero))
        }
    }

    @Test
    fun anObliqueContactDoesNotCertifyAStrictNeighbourhood() {
        for (points in listOf(triangle, triangle.reversed())) {
            val prism = prism(points)
            fun at(x: Double, z: Double = .5): BoxRelation {
                val probe = point(x, 2.5) + fixed(z)
                val frame = requireNotNull(IdealPrismFrame.original(probe)
                    .inverse(List(3) { fixed(3.5) }, origin, null))
                return prism.classify(frame, fixed(z / 3.5))
            }
            assertEquals(BoxRelation.INSIDE, at(Math.nextDown(1.0)))
            assertEquals(BoxRelation.UNKNOWN, at(1.0))
            assertEquals(BoxRelation.OUTSIDE, at(Math.nextUp(1.0)))
            assertEquals(BoxRelation.UNKNOWN, at(.9, 0.0))
            assertEquals(BoxRelation.OUTSIDE, at(.9, -.25))
        }
    }

    @Test
    fun motionCanCancelOnlyWithAProvenCommonExpression() {
        val u = AffineValue.input("u", RealInterval(-.5, .5))
        val v = AffineValue.input("v", u.bounds)
        val hints = IdealCapHints()
        val frame = IdealPrismFrame.original(point(.25, .25) + fixed(.5), hints)
        fun shifted(other: AffineValue) = requireNotNull(
            frame.inverse(unit, listOf(u.bounds, other.bounds, fixed(0.0)), listOf(u, other, 0)))
        assertEquals(1, shifted(u.negated()).side(-one, -one, one))
        assertEquals(0, shifted(v.negated()).side(-one, -one, one))
        assertNull(hints.split)
        // The second motion cannot affect a supporting plane normal to X.
        assertEquals(0, shifted(v).side(one, zero, zero))
        assertEquals(IntervalSplitHint("u", Math.nextDown(.25), listOf(.25)), hints.split)
        assertNull(frame.inverse(unit, listOf(u.bounds) + origin.drop(1), null))
        assertNull(frame.inverse(origin, origin, null))
        assertNull(frame.unrotate(listOf(fixed(0.0), fixed(45.0), fixed(0.0))))
    }

    @Test
    fun extrusionKeepsBothContactsThroughAReflectedAndPermutedAxis() {
        // The local Z coordinate is the negated world X divided by 3.5.
        fun at(x: RealInterval, open: Boolean): BoxRelation {
            val box = listOf(x, RealInterval(.1, .2), RealInterval(.2, .3))
            val local = requireNotNull(IdealPrismFrame.original(box)
                .inverse(listOf(fixed(-3.5), fixed(1.0), fixed(1.0)), origin, null)
                ?.unrotate(listOf(0.0, 90.0, 0.0).map(::fixed)))
            return local.extrusion(fixed(2.0), null, centered = true, open)
        }
        val full = RealInterval(-3.5, 3.5)
        assertEquals(BoxRelation.UNKNOWN, at(full, false))
        assertEquals(BoxRelation.INSIDE, at(full, true))
        for (x in listOf(RealInterval(-4.0, -3.5), RealInterval(3.5, 4.0))) {
            assertEquals(BoxRelation.UNKNOWN, at(x, false))
            assertEquals(BoxRelation.OUTSIDE, at(x, true))
        }
        assertEquals(BoxRelation.UNKNOWN, at(fixed(3.5), false))
        assertEquals(BoxRelation.INSIDE, at(fixed(Math.nextDown(3.5)), false))
        assertEquals(BoxRelation.OUTSIDE, at(fixed(Math.nextUp(3.5)), false))
    }

    @Test
    fun motionOfOneCapCanBeProvedIndependentlyOfTheOther() {
        val x = AffineValue.input("x", RealInterval(1.0, 2.0))
        val y = AffineValue.input("y", x.bounds)
        val shift = x.negated()
        val hints = IdealCapHints()
        fun moved(z: RealInterval) = requireNotNull(
            IdealPrismFrame.original(point(.5, .5) + z, hints)
                .inverse(unit, origin.take(2) + shift.bounds, listOf(0, 0, shift)))
        // Constant top only for the same input. Independent axes can
        // place the very same probe on either side of the cap.
        val probe = moved(fixed(.25))
        assertEquals(BoxRelation.OUTSIDE, probe.extrusion(x.bounds, x.motion, false, false))
        assertEquals(BoxRelation.UNKNOWN, probe.extrusion(y.bounds, y.motion, false, false))
        // A guaranteed minimum height still suffices to cover the layer.
        val high = requireNotNull(y.motion?.append("+", 5.0))
        val span = RealInterval(6.0, 7.0)
        assertEquals(BoxRelation.INSIDE, probe.extrusion(span, high, false, false))
        assertNull(hints.split)
        val crossing = moved(RealInterval(-1.75, -1.25))
        assertEquals(BoxRelation.UNKNOWN, crossing.extrusion(span, high, false, false))
        assertEquals(IntervalSplitHint("x", Math.nextDown(1.25),
            listOf(1.25, Math.nextDown(1.75), 1.75)), hints.split)
    }

    @Test
    fun halvingSubnormalHeightIsExactAtTheCaps() {
        val d = Double.MIN_VALUE
        val frame = IdealPrismFrame.original(point(.5, .5) + fixed(0.0))
        assertEquals(BoxRelation.INSIDE, frame.extrusion(fixed(d), null, centered = true, open = false))
    }

    @Test
    fun invalidOrNonconvexProfilesGiveNoSupportingPlane() {
        val center = IdealPrismFrame.original(point(.2, .2) + fixed(.5))
        val notch = triangle.take(2) + listOf(point(.25, .25), triangle.last())
        val star = listOf(point(0.0, 3.0), point(-2.0, -3.0), point(3.0, 1.0),
            point(-3.0, 1.0), point(2.0, -3.0))
        val flat = triangle.take(2) + listOf(point(.5, .5), triangle.last())
        for (points in listOf(notch, star, flat, triangle + listOf(triangle.first())))
            assertEquals(BoxRelation.UNKNOWN, prism(points).classify(center, fixed(.5)))
        var visits = 0
        assertFailsWith<DiagramBudgetExceeded> {
            prism { if (++visits > 4) throw DiagramBudgetExceeded("edge test") }.classify(center, fixed(.5))
        }
    }
}
