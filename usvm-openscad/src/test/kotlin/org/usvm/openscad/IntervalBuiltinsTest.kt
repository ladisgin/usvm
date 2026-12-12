package org.usvm.openscad

import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IntervalBuiltinsTest {
    private fun op(name: String, vararg values: Any?) =
        intervalOperation(name, values.toList(), IntervalRealTheory, OrderFacts())

    private fun covers(result: Any?, vararg values: Double) {
        val span = intervalNumber(result, OrderFacts())
        for (value in values) assertTrue(span.lower <= value && value <= span.upper, "$value outside $span")
    }

    @Test
    fun malformedArgumentsKeepTheirNativeMeaning() {
        val x = AffineValue.input("x", RealInterval(0.1, 0.5))
        assertNull(op("rands", 1.0, "bad", x, 42.0))
        assertEquals(listOf(0.0, 1.0), op("search", x, listOf(x, x), "bad"))
        assertEquals(listOf(0.0), op("search", x, listOf(x, x)))
    }

    @Test
    fun discreteResultsKeepHalfTiesAndZeroCrossings() {
        assertEquals(RealInterval(-1.0, 1.0), op("sign", RealInterval(-Double.MIN_VALUE, Double.MIN_VALUE)))
        assertEquals(-1.0, op("sign", RealInterval(-10.0, -0.1)))
        assertEquals(1.0, op("round", RealInterval(0.5, Math.nextDown(1.5))))
        assertEquals(-1.0, op("round", RealInterval(Math.nextUp(-1.5), -0.5)))
        assertEquals(RealInterval(-2.0, 2.0), op("round", RealInterval(-1.5, 1.5)))
        assertEquals((-0.0).toRawBits(), (op("round", RealInterval(-0.25, -0.1)) as Double).toRawBits())
    }

    @Test
    fun logarithmsAndExponentialRespectDomainAndBase() {
        val positive = RealInterval(1.0, 10.0)
        covers(op("ln", positive), 0.0, Math.log(10.0))
        covers(op("exp", positive), Math.exp(1.0), Math.exp(10.0))
        covers(op("log", positive), 0.0, 1.0)
        assertTrue((op("log", positive) as RealInterval).lower >= 0.0)
        covers(op("log", RealInterval(0.25, 0.5), 4.0), -2.0, -1.0)
        covers(op("log", 2, RealInterval(0.5, 8.0)), -1.0, 3.0)
        assertEquals(3.0, ValueOperations.apply("log", listOf(2, 8)))
        assertFailsWith<IntervalRefinement> { op("log", RealInterval(0.5, 1.5), 4) }
        assertFailsWith<IntervalRefinement> { op("ln", RealInterval(0.0, 1.0)) }
        assertFailsWith<IntervalRefinement> { op("exp", RealInterval(700.0, 800.0)) }
    }

    @Test
    fun powersCoverInteriorMinimumAndAllFourCorners() {
        for (name in listOf("pow", "^")) {
            val both = RealInterval(-3.0, 2.0)
            covers(op(name, both, 2), 0.0, 9.0)
            assertEquals(0.0, (op(name, both, 2) as RealInterval).lower)
            covers(op(name, both, 3), -27.0, 8.0)
            covers(op(name, RealInterval(-2.0, -1.0), -1), -1.0, -0.5)
            covers(op(name, both, 0), 1.0)
            val result = op(name, RealInterval(0.25, 3.0), RealInterval(-3.0, 2.5))
            for (x in listOf(0.25, 0.8, 1.0, 3.0)) {
                for (y in listOf(-3.0, -0.1, 0.0, 2.5)) covers(result, x.pow(y))
            }
            assertFailsWith<IntervalRefinement> { op(name, both, -1) }
            assertFailsWith<IntervalRefinement> { op(name, both, 0.5) }
            assertFailsWith<IntervalRefinement> { op(name, RealInterval(1.0, Double.MAX_VALUE), 2) }
        }
    }

    @Test
    fun remainderHasDividendSignEvenForNegativeDivisors() {
        val x = RealInterval(-1.5, 1.0)
        assertEquals(x, op("%", x, -2))
        val y = RealInterval(-3.0, -2.0)
        covers(op("%", RealInterval(-5.0, -1.0), y), -2.9, -0.0)
        val positive = op("%", RealInterval(1.0, 5.0), y) as RealInterval
        assertTrue(positive.lower >= 0.0)
        covers(positive, 0.0, 2.9)
        assertFailsWith<IntervalRefinement> { op("%", x, x) }
    }

    @Test
    fun lookupsRespectSortedBreakpointsDuplicateKeysAndRoundedWeights() {
        val table = listOf(listOf(2, 3), listOf(1, -4), listOf(1, 9), listOf(4, 6))
        covers(op("lookup", RealInterval(-1.0, 5.0), table), -4.0, 3.0, 6.0)
        assertEquals(RealInterval(-4.0, -4.0), op("lookup", RealInterval(1.0, 1.0), table))
        val moving = listOf(listOf(0, RealInterval(1.0, 2.0)), listOf(1, 3))
        covers(op("lookup", 0.5, moving), 2.0, 2.5)
        // For p=1, a contracted sum can put the nominally constant value
        // just above five, and thereby change ceil(lookup(...)).
        val constant = listOf(listOf(0, 5), listOf(3, 5))
        covers(op("lookup", RealInterval(1.0, 1.0), constant), 5.0, Math.nextUp(5.0))
        assertFailsWith<IntervalRefinement> {
            op("lookup", 0.5, listOf(listOf(RealInterval(0.0, 1.0), 1)))
        }
    }

    @Test
    fun vectorOperationsIncludeFusedAndUnfusedRounding() {
        val delta = Math.scalb(1.0, -27)
        val u = RealInterval(1 + delta, 1 + delta)
        covers(op("cross", listOf(u, 1), listOf(1, 1 - delta)), 0.0, -delta * delta)
        val v = op("cross", listOf(u, 1, 0), listOf(1, 1 - delta, 0)) as List<*>
        covers(v[2], 0.0, -delta * delta)
        val year = RealInterval(2025.0, 2026.0)
        covers(op("version_num", listOf(year, 1)), 20250100.0, 20260100.0)
        covers(op("version_num", listOf(year, 1, 15)), 20250115.0, 20260115.0)
    }

    @Test
    fun stringsAndSelectorsRequireStableDiscreteResults() {
        val i = RealInterval(1.0, Math.nextDown(2.0))
        assertEquals("б", op("index", "aб", i))
        assertEquals(3, op("index", listOf(2, 3), i))
        assertNull(op("index", listOf(2), i))
        assertEquals(2, op("index", listOf(2), RealInterval(-0.9, 0.9)))
        assertEquals("ABC", op("chr", listOf(65, RealInterval(66.0, 66.2)), 67))
        assertEquals("v=[1]", op("str", "v=", listOf(RealInterval(1.0, Math.nextUp(1.0)))))
        assertFailsWith<UnsupportedOperationException> { op("str", listOf(i)) }
        assertFailsWith<IntervalRefinement> { op("chr", RealInterval(65.0, 66.0)) }
        assertFailsWith<IntervalRefinement> { op("index", listOf(2, "3"), RealInterval(0.5, 1.0)) }
    }

    @Test
    fun varyingNumericSelectorsCoverTheWholeImage() {
        assertEquals(RealInterval(2.0, 3.0), op("index", listOf(2, 3), RealInterval(0.5, 1.0)))
        assertEquals(RealInterval(-8.0, 5.0), op("index", listOf(2, RealInterval(-8.0, 5.0), 2),
            RealInterval(-0.5, 2.0)))
        assertFailsWith<IntervalRefinement> { op("index", listOf(2, 3), RealInterval(0.5, 2.0)) }
        assertFailsWith<IntervalRefinement> { op("index", listOf(2, Double.NaN), RealInterval(0.5, 1.0)) }
        assertFailsWith<IntervalRefinement> { op("index", List(66) { 1 }, RealInterval(0.0, 65.0)) }
    }

    @Test
    fun uncertainSearchMatchRequiresBranching() {
        assertEquals(emptyList<Double>(), op("search", RealInterval(0.1, 0.9), listOf(1, 2)))
        assertEquals(listOf(1.0), op("search", RealInterval(2.0, 2.0), listOf(1, 2)))
        assertEquals(listOf(0.0), op("search", listOf(1), listOf(1, RealInterval(0.5, 1.5))))
        assertFailsWith<IntervalRefinement> { op("search", RealInterval(0.0, 2.0), listOf(1)) }
    }

    @Test
    fun seededSamplesUseTheSameDrawsAcrossChangingEndpoints() {
        val samples = op("rands", 0, RealInterval(1.0, 2.0), 3, 42) as List<*>
        assertEquals(3, samples.size)
        val units = scadRandom(listOf(0, 1, 3, 42))!!
        for (i in samples.indices) covers(samples[i], units[i], 2 * units[i])
        assertFailsWith<IntervalRefinement> { op("rands", 0, 1, 3, RealInterval(40.0, 42.0)) }
        assertFailsWith<IntervalRefinement> { op("rands", 0, 1, RealInterval(2.0, 3.0), 42) }
    }
}
