package org.usvm.openscad

import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DiscreteRangeHintsTest {
    private fun op(name: String, vararg arguments: Any?): Any? =
        intervalOperation(name, arguments.toList(), IntervalRealTheory, OrderFacts())

    @Test
    fun splitUsesSequencedBinary64InstructionsForNestedQuantization() {
        val ends = listOf("0x1.45f306dc9c883p+2", "0x1.976fc893c3aa4p+2",
            "0x1.e8ec8a4aeacc4p+2", "0x1.1d34a60108f72p+3").map(java.lang.Double::valueOf)
        var lo = 4.0
        for (end in ends) {
            DiscreteRangeHints.withTracking {
                val r = AffineValue.input("r", RealInterval(lo, 9.0))
                val arcs = op("/", op("*", op("*", op("abs", r), 2.0), Math.PI), 2.0)
                val sides = op("ceil", op("max", 5.0, op("min", 30.0, arcs)))
                val count = op("*", 4.0, op("ceil", op("/", sides, 4.0)))
                val refusal = assertFailsWith<IntervalRefinement> { op("range", 1.0, count) }
                assertEquals(IntervalSplitHint("r", end), refusal.split)
            }
            lo = Math.nextUp(end)
        }
    }

    @Test
    fun splitHandlesDecreasingExpressionsAcrossZeroAndSubnormalBoundary() {
        DiscreteRangeHints.withTracking {
            val r = AffineValue.input("z", RealInterval(-Double.MIN_VALUE, Double.MIN_VALUE))
            val rounded = op("floor", op("-", r))
            val hint = DiscreteRangeHints.suggest(rounded)
            assertEquals("z", hint?.input)
            assertEquals(Double.MIN_VALUE, Math.nextUp(requireNotNull(hint).leftUpper))
        }
    }

    @Test
    fun oneSidedRoundingCanSupplyASignedZeroLoopBound() {
        for ((name, span, expected) in listOf(
            Triple("floor", RealInterval(0.2, 0.4), 0.0),
            Triple("ceil", RealInterval(-0.4, -0.2), -0.0),
        )) {
            val bound = op(name, AffineValue.input("r", span)) as Double
            assertEquals(expected.toRawBits(), bound.toRawBits())
            assertEquals(ValueOperations.apply("range", listOf(0.0, expected)), op("range", 0.0, bound))
        }
        val uncertain = op("ceil", AffineValue.input("r", RealInterval(-0.4, 0.0)))
        assertFailsWith<IntervalRefinement> { op("range", 0.0, uncertain) }
    }

    @Test
    fun quantizedLoopCountsAreFixedOnEitherSideOfARoundedThreshold() {
        fun argument(lo: Double, hi: Double) =
            op("/", op("-", AffineValue.input("width", RealInterval(lo, hi)), 6), 15)
        val left = argument(99.0, Math.nextDown(111.0))
        val right = argument(111.0, 121.0)
        assertEquals(6.0, op("floor", left))
        assertEquals(7.0, op("floor", right))
        assertEquals(-6.0, op("ceil", op("-", left)))
        assertEquals(-7.0, op("ceil", op("-", right)))
        val both = op("floor", argument(Math.nextDown(111.0), 111.0))
        assertEquals(RealInterval(6.0, 7.0), intervalBoundsOrNull(both))
        assertFailsWith<IntervalRefinement> { op("range", 0, op("-", both, 1)) }
    }

    @Test
    fun scalarReplayHonoursCancellationAndLeavesAmbiguousZeroUnresolved() {
        val x = AffineValue.input("x", RealInterval(1.0, 1.0))
        val large = Math.scalb(1.0, 53)
        // The first addition rounds down to large before the subtraction.
        val zero = op("-", op("+", x, large), large)
        assertEquals(0.0, op("sign", zero))
        assertEquals(1.0, op("round", op("+", zero, 0.5)))
        assertEquals(-1.0, op("round", op("-", zero, 0.5)))
        val tiny = AffineValue.input("y", RealInterval(-Double.MIN_VALUE, Double.MIN_VALUE))
        for (operation in listOf("floor", "ceil", "round")) {
            val ambiguous = op(operation, op("/", tiny, 2.0))
            assertFailsWith<IntervalRefinement> { op("range", 1, ambiguous) }
        }
    }

    @Test
    fun skipsMissingProvenanceAndRestoresTrackingAfterExit() {
        val r = AffineValue.input("a", RealInterval(-0.5, 2.0))
        val s = AffineValue.input("b", RealInterval(-1.0, 1.0))
        val rounded = DiscreteRangeHints.withTracking {
            assertNull(DiscreteRangeHints.suggest(r))
            assertNull(DiscreteRangeHints.suggest(op("ceil", op("+", r, s))))
            op("ceil", r)
        }
        assertNull(DiscreteRangeHints.suggest(rounded))
    }
}
