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
    fun dotStillIncludesUnroundedProductInFusedAccumulation() {
        val delta = Math.scalb(1.0, -27)
        val point = RealInterval(1.0 + delta, 1.0 + delta)
        assertEquals(RealInterval(1.0, 1.0), op("*", point, 1.0 - delta))
        val result = op("*", listOf(-1.0, point), listOf(1.0, 1.0 - delta)) as RealInterval
        assertTrue(result.lower <= -delta * delta && result.upper >= 0.0)
    }
}
