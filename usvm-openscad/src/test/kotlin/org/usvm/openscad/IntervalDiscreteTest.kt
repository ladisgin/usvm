package org.usvm.openscad

import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IntervalDiscreteTest {
    private val x = AffineValue.input("x", RealInterval(-1e16, 1e16))

    private fun op(name: String, vararg args: Any?, facts: OrderFacts = OrderFacts()): Any? =
        intervalOperation(name, args.toList(), IntervalRealTheory, facts)

    private fun OrderFacts.guard(name: String, edge: Double): OrderFacts =
        assume(assertFailsWith<OrderSplit> { compare(name, x, edge) }, true)

    @Test
    fun signedZeroAndTheNearestSubnormalKeepTheirNativeResults() {
        for (zero in listOf(-0.0, 0.0)) {
            val point = RealInterval(zero, zero)
            assertEquals(0.0, op("sign", point))
            assertEquals(zero.toRawBits(), (ValueOperations.apply("round", listOf(zero)) as Double).toRawBits())
        }
        val tiny = RealInterval(-Double.MIN_VALUE, Double.MIN_VALUE)
        assertEquals(RealInterval(-0.0, 0.0), op("round", tiny))
        assertEquals(RealInterval(-1.0, 1.0), op("sign", tiny))
        for (s in listOf(-1.0, 1.0)) {
            val facts = OrderFacts().guard(if (s > 0) ">" else "<", 0.0)
                .guard(if (s > 0) "<" else ">", s * 0.5)
            assertEquals(s, op("sign", x, facts = facts))
            assertEquals((s * 0.0).toRawBits(), (op("round", x, facts = facts) as Double).toRawBits())
        }
    }

    @Test
    fun strictAndClosedGuardsNarrowAlreadyComputedResults() {
        val q = op("round", x)
        val s = op("sign", x)
        for (sign in listOf(-1.0, 1.0)) {
            val facts = OrderFacts().guard(if (sign > 0) ">=" else "<=", sign * 0.5)
                .guard(if (sign > 0) "<" else ">", sign * 1.5)
            assertEquals(RealInterval(sign, sign), intervalNumber(q, facts))
            assertEquals(RealInterval(sign, sign), intervalNumber(s, facts))
            assertEquals(sign, op("round", x, facts = facts))
        }
        val y = AffineValue.input("y", x.bounds)
        assertEquals(true, op("==", q, op("round", x)))
        assertFailsWith<IntervalRefinement> { op("==", q, op("round", y)) }
        assertFailsWith<IntervalRefinement> { op("==", q, s) }
        assertFailsWith<IntervalRefinement> { op("==", op("+", q, 1), 1) }
        assertEquals(false, op("==", q, 1.5))
        assertEquals(true, op("!=", 0.125, s))
    }

    @Test
    fun everyComparisonAgreesWithTheNativeScalarRuleAtAndAroundEachCut() {
        val edge = Math.scalb(1.0, 52)
        val cuts = listOf(-edge - 1, -edge, -edge + 0.5, -1.5, -0.5, -0.0,
            0.0, 0.5, 1.5, edge - 0.5, edge, edge + 1)
        val samples = cuts.flatMap { listOf(Math.nextDown(it), it, Math.nextUp(it)) }
        val limits = listOf(-edge - 1, -edge, -edge + 1, -2.0, -1.0, -0.25, 0.0,
            0.25, 1.0, 2.0, edge - 1, edge, edge + 1)
        for (name in listOf("round", "sign")) for (negated in listOf(false, true)) {
            val value = if (negated) op("-", op(name, x)) else op(name, x)
            for (relation in listOf("<", "<=", ">", ">=", "==", "!=")) for (limit in limits) {
                fun check(facts: OrderFacts, points: List<Double>, depth: Int) {
                    val result = try {
                        op(relation, value, limit, facts = facts)
                    } catch (split: OrderSplit) {
                        assertTrue(depth < 2, "Too many splits for $name $relation $limit")
                        assertEquals(x.input, split.left as RealInput)
                        val right = split.right as Double
                        val (yes, no) = points.partition {
                            val order = if (it < right) 1 else if (it > right) 4 else 2
                            split.mask and order != 0
                        }
                        check(facts.assume(split, true), yes, depth + 1)
                        check(facts.assume(split, false), no, depth + 1)
                        return
                    }
                    for (point in points) {
                        val resultAtPoint = ValueOperations.apply(name, listOf(point)) as Double
                        val scalar = if (negated) -resultAtPoint else resultAtPoint
                        assertEquals(ValueOperations.apply(relation, listOf(scalar, limit)), result,
                            "$name($point) $relation $limit")
                        val span = intervalNumber(value, facts)
                        assertTrue(scalar in span.lower..span.upper)
                    }
                }
                check(OrderFacts(), samples, 0)
            }
        }
    }

    @Test
    fun idealCoverageGetsEveryTransitionIncludingTheZeroSingleton() {
        DiscreteRangeHints.withTracking(8) {
            val input = AffineValue.input("x", RealInterval(-1.5, 1.5))
            val sign = DiscreteRangeHints.suggest(op("sign", input))
            assertEquals(IntervalSplitHint("x", -Double.MIN_VALUE, listOf(0.0)), sign)
            val rounded = DiscreteRangeHints.suggest(op("round", input))
            assertEquals(IntervalSplitHint("x", -1.5,
                listOf(-0.5, Math.nextDown(0.5), Math.nextDown(1.5))), rounded)
        }
    }
}
