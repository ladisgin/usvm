package org.usvm.openscad

import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Binary64ScaleTest {
    private fun op(name: String, vararg arguments: Any?): Any? =
        if (arguments.any(::containsInterval))
            intervalOperation(name, arguments.toList(), IntervalRealTheory, OrderFacts())
        else ValueOperations.apply(name, arguments.toList())

    @Test
    fun ceilAfterRoundedScalingSeparatesAdjacentBinary64Transitions() {
        fun facets(radius: RealInterval): Any? {
            val r = op("abs", AffineValue.input("r", radius))
            val arcs = op("/", op("*", op("*", r, 2.0), Math.PI), 2.0)
            val sides = op("ceil", op("max", 5.0, op("min", 30.0, arcs)))
            return op("*", 4.0, op("ceil", op("/", sides, 4.0)))
        }

        // Inclusive upper ends for n=16,20,24,28 under OpenSCAD's sequenced operations.
        val ends = listOf("0x1.45f306dc9c883p+2", "0x1.976fc893c3aa4p+2",
            "0x1.e8ec8a4aeacc4p+2", "0x1.1d34a60108f72p+3").map(java.lang.Double::valueOf)
        var first = 4.0
        for ((i, end) in (ends + 9.0).withIndex()) {
            val n = 16.0 + i * 4.0
            assertEquals(n, facets(RealInterval(first, end)))
            first = Math.nextUp(end)
            if (end != 9.0) assertEquals(RealInterval(n, n + 4.0), facets(RealInterval(end, first)))
        }
    }

    @Test
    fun affineScalingKeepsRoundedBoundsAndAllowsFusedDotProducts() {
        val delta = Math.scalb(1.0, -27)
        val point = 1.0 + delta
        val k = 1.0 - delta
        val x = AffineValue.input("x", RealInterval(point, point))
        for (product in listOf(op("*", x, k), op("*", k, x))) {
            assertEquals(RealInterval(1.0, 1.0), (product as AffineValue).bounds)
        }
        val dot = op("*", listOf(-1.0, x), listOf(1.0, k))
        val bounds = requireNotNull(intervalBoundsOrNull(dot))
        assertTrue(bounds.lower <= -delta * delta && bounds.upper >= 0.0)
        val tiny = AffineValue.input("tiny", RealInterval(-Double.MIN_VALUE, Double.MIN_VALUE))
        assertEquals(RealInterval(-0.0, 0.0), intervalBoundsOrNull(op("/", tiny, 3.0)))
    }

    @Test
    fun scalingHandlesSignsSubnormalEndpointsAndNonfiniteResults() {
        val span = RealInterval(-1.0, 3.0)
        assertEquals(RealInterval(-6.0, 2.0), op("*", -2.0, span))
        assertEquals(RealInterval(-1.5, 0.5), op("/", span, -2.0))
        val tiny = RealInterval(-Double.MIN_VALUE, Double.MIN_VALUE)
        val zeros = op("/", tiny, 2.0) as RealInterval
        assertEquals((-0.0).toRawBits(), zeros.lower.toRawBits())
        assertEquals(0.0.toRawBits(), zeros.upper.toRawBits())
        for (k in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertFailsWith<UnsupportedOperationException> { op("*", span, k) }
            assertFailsWith<UnsupportedOperationException> { op("*", k, span) }
            assertFailsWith<UnsupportedOperationException> { op("/", span, k) }
        }
        assertFailsWith<IntervalRefinement> { op("/", span, -0.0) }
        assertFailsWith<IntervalRefinement> { op("*", span, Double.MAX_VALUE) }
    }

    @Test
    fun differenceSignAtSubnormalInputsRequiresAStrictPathConstraint() {
        val span = RealInterval(0.0, 2 * Double.MIN_VALUE)
        val x = AffineValue.input("x", span)
        val y = AffineValue.input("y", span)
        val difference = op("-", x, y)
        val root = OrderFacts()
        val split = assertFailsWith<OrderSplit> { root.compare(">", x, y) }
        assertEquals(null, root.compare(">", difference, 0.0))
        assertEquals(true, root.assume(split, true).compare(">", difference, 0.0))
        assertEquals(false, root.assume(split, false).compare("<", 0.0, difference))
        assertEquals(null, root.assume(split, true).compare(">", difference, Double.MIN_VALUE))
    }

    @Test
    fun repeatedInputSquareHandlesNegativeBoundsUnderflowAndOverflow() {
        val x = AffineValue.input("x", RealInterval(-3.0, -2.0))
        assertEquals(RealInterval(4.0, 9.0), op("*", x, x))
        val tiny = AffineValue.input("tiny", RealInterval(Double.MIN_VALUE, 1e-200))
        assertEquals(RealInterval(0.0, 0.0), op("*", tiny, tiny))
        assertEquals(1.0, op("/", tiny, tiny))
        val huge = AffineValue.input("huge", RealInterval(1.0, Double.MAX_VALUE))
        assertFailsWith<IntervalRefinement> { op("*", huge, huge) }
    }

    @Test
    fun repeatedInputSquareStillEnclosesUnroundedDotProduct() {
        val delta = Math.scalb(1.0, -27)
        val point = 1.0 + delta
        val x = AffineValue.input("x", RealInterval(point, point))
        val rounded = point * point
        assertEquals(RealInterval(rounded, rounded), op("*", x, x))
        // A fused addition retains the residual delta^2 that scalar multiplication loses.
        val result = op("*", listOf(-rounded, x), listOf(1.0, x)) as RealInterval
        assertTrue(result.lower <= 0.0 && result.upper >= delta * delta)
    }

    @Test
    fun dotStillIncludesUnroundedProductInFusedAccumulation() {
        val delta = Math.scalb(1.0, -27)
        val point = RealInterval(1.0 + delta, 1.0 + delta)
        assertEquals(RealInterval(1.0, 1.0), op("*", point, 1.0 - delta))
        val result = op("*", listOf(-1.0, point), listOf(1.0, 1.0 - delta)) as RealInterval
        assertTrue(result.lower <= -delta * delta && result.upper >= 0.0)
    }
}
