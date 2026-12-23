package org.usvm.openscad

import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IdealCylinderHeightTest {
    private fun op(name: String, vararg args: Any?) =
        intervalOperation(name, args.toList(), IntervalRealTheory, OrderFacts())

    private fun height(value: Any?, centered: Boolean = false) =
        requireNotNull(IdealCylinderHeight.of(value, centered))

    @Test
    fun oneRoundedAdditionThenExactTranslationSeparatesBothProbeFaces() {
        val shift = -BigDecimal(0.1)
        val probe = RealInterval(5.4, 5.6)
        for (reversed in listOf(false, true)) {
            fun cylinder(lo: Double, hi: Double): IdealCylinderHeight {
                val x = AffineValue.input("s", RealInterval(lo, hi))
                return height(if (reversed) op("+", 0.1, x) else op("+", x, 0.1))
            }
            val entire = cylinder(5.0, 6.0)
            assertEquals(BoxRelation.UNKNOWN, entire.relation(probe, shift))
            assertEquals(IntervalSplitHint("s", 5.4, listOf(5.6)), entire.hint(probe, shift))
            val left = cylinder(5.0, 5.4)
            val middle = cylinder(Math.nextUp(5.4), 5.6)
            val right = cylinder(Math.nextUp(5.6), 6.0)
            assertEquals(BoxRelation.OUTSIDE, left.relation(probe, shift))
            assertEquals(BoxRelation.UNKNOWN, middle.relation(probe, shift))
            assertEquals(BoxRelation.INSIDE, middle.relation(RealInterval(5.4, 5.4), shift))
            assertEquals(BoxRelation.OUTSIDE, middle.relation(RealInterval(5.6, 5.6), shift))
            assertEquals(BoxRelation.INSIDE, right.relation(probe, shift))
            for (child in listOf(left, middle, right)) assertNull(child.hint(probe, shift))
        }
    }

    @Test
    fun exactContactWithEachFaceIsIsolatedAndRemainsUnknown() {
        val probe = RealInterval(2.0, 3.0)
        val cylinder = height(AffineValue.input("h", RealInterval(1.0, 4.0)))
        assertEquals(IntervalSplitHint("h", Math.nextDown(2.0), listOf(2.0, Math.nextDown(3.0), 3.0)),
            cylinder.hint(probe, BigDecimal.ZERO))
        for (h in listOf(2.0, 3.0)) {
            val fixed = height(h)
            assertEquals(BoxRelation.UNKNOWN, fixed.relation(probe, BigDecimal.ZERO))
            assertEquals(BoxRelation.UNKNOWN, fixed.relation(RealInterval(0.0, 0.0), BigDecimal.ZERO))
            assertNull(fixed.hint(probe, BigDecimal.ZERO))
        }
    }

    @Test
    fun decreasingCenteredHeightUsesTheSameThresholdAtOppositeCaps() {
        val x = AffineValue.input("x", RealInterval(1.0, 4.0))
        val cylinder = height(op("-", 5.0, x), centered = true)
        val shift = BigDecimal(3.25)
        val expected = IntervalSplitHint("x", Math.nextDown(3.0), listOf(3.0))
        for (z in listOf(2.25, 4.25)) {
            assertEquals(expected, cylinder.hint(RealInterval(z, z), shift))
        }
        assertEquals(expected, cylinder.hint(RealInterval(2.25, 4.25), shift))
        assertEquals(BoxRelation.INSIDE, cylinder.relation(RealInterval(3.0, 3.5), shift))
        assertEquals(BoxRelation.OUTSIDE, cylinder.relation(RealInterval(0.5, 1.0), shift))
        assertEquals(BoxRelation.UNKNOWN, cylinder.relation(RealInterval(1.25, 1.25), shift))
    }

    @Test
    fun roundingPlateauIncludesBothTiesToEvenAcrossZero() {
        val x = AffineValue.input("x", RealInterval(-1e-15, 1e-15))
        val cylinder = height(op("+", 1.0, x))
        val first = -Math.scalb(1.0, -54)
        val last = Math.scalb(1.0, -53)
        assertEquals(IntervalSplitHint("x", Math.nextDown(first), listOf(last)),
            cylinder.hint(RealInterval(1.0, 1.0), BigDecimal.ZERO))
    }

    @Test
    fun subnormalCutKeepsBothZeroSignsAndIdealCenteringDoesNotUnderflow() {
        val d = Double.MIN_VALUE
        val x = AffineValue.input("x", RealInterval(-d, d))
        val cylinder = height(op("+", 4 * d, x))
        assertEquals(IntervalSplitHint("x", -d, listOf(0.0)),
            cylinder.hint(RealInterval(4 * d, 4 * d), BigDecimal.ZERO))
        assertEquals(BoxRelation.INSIDE,
            height(d, centered = true).relation(RealInterval(0.0, 0.0), BigDecimal.ZERO))
    }

    @Test
    fun rejectsUncertainAndMultiplyRoundedHeights() {
        val domain = RealInterval(5.0, 6.0)
        val x = AffineValue.input("x", domain)
        val y = AffineValue.input("y", domain)
        val repeated = op("-", op("+", x, 0.1), 0.1)
        for (value in listOf(null, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, domain,
            op("+", x, y), repeated, op("/", x, 3.0))) {
            assertNull(IdealCylinderHeight.of(value, centered = false))
        }
    }
}
