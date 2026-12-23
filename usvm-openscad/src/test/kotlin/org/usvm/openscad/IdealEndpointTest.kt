package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class IdealEndpointTest {
    private fun split(op: String, a: Any, b: Any) =
        assertFailsWith<OrderSplit> { OrderFacts().compare(op, a, b) }

    @Test
    fun theCutMustIsolateExactlyTheOneValueWithADifferentOutcome() {
        val x = AffineValue.input("h", RealInterval(1.0, 2.0))
        for (op in listOf("==", "!=", "<", ">", "<=", ">=")) {
            for (edge in listOf(1.0, 2.0)) for (reversed in listOf(false, true)) {
                fun args(value: Any) = if (reversed) listOf(edge, value) else listOf(value, edge)
                fun test(value: Double) = ValueOperations.apply(op, args(value))
                val (a, b) = args(x)
                val expected = if (test(edge) == test(1.5)) null
                    else IntervalSplitHint("h", if (edge == 1.0) edge else Math.nextDown(edge))
                assertEquals(expected, split(op, a, b).endpointHint(), "$a $op $b")
            }
        }
    }

    @Test
    fun onlyAConstantOnAnActualEndpointOfTheBoxProvidesAHint() {
        val x = AffineValue.input("x", RealInterval(1.0, 2.0))
        val y = AffineValue.input("y", RealInterval(2.0, 2.0))
        assertNull(split("<", x, y).endpointHint())
        assertNull(split("==", y, 2.0).endpointHint())
        assertNull(split(">", x, 0.0).endpointHint())
        val path = OrderFacts().assume(split("<=", x, 1.5), true)
        val inner = assertFailsWith<OrderSplit> { path.compare("<", x, 1.5) }
        assertNull(inner.endpointHint())
    }

    @Test
    fun adjacentEndpointsAndBothSignsOfZeroStayCovered() {
        val tiny = Double.MIN_VALUE
        for ((lo, hi) in listOf(-tiny to 0.0, -0.0 to tiny, Math.nextDown(1.2) to 1.2)) {
            val domain = RealInterval(lo, hi)
            val x = AffineValue.input("x", domain)
            for (edge in listOf(lo, hi)) {
                val hint = requireNotNull(split("==", x, edge).endpointHint())
                val visits = mutableListOf<RealInterval>()
                val result = coverIdealHeight("x", domain, 3, { true }) { region ->
                    visits.add(region)
                    val report = if (region == domain)
                        """{"status":"refine","intervalSplit":{"input":"x","leftUpper":${hint.leftUpper}}}"""
                    else """{"status":"ideal_observed","idealCsgZ":{"relation":"satisfied"}}"""
                    JsonParser.parseString(report).asJsonObject
                }
                assertEquals("ideal_satisfied", result["status"].asString)
                val left = RealInterval(lo, if (lo == 0.0) 0.0 else lo)
                val right = RealInterval(if (hi == 0.0) -0.0 else hi, hi)
                assertEquals(listOf(domain, left, right), visits)
            }
        }
    }

    @Test
    fun signAndRoundGuardsCanAlsoExposeAnOrderOnTheInput() {
        val input = RealInput("x", RealInterval(0.0, .5))
        fun hint(name: String, op: String, k: Double) = assertFailsWith<OrderSplit> {
            DiscreteInput(name, input).compare(op, k, OrderFacts())
        }.endpointHint()
        assertEquals(IntervalSplitHint("x", 0.0), hint("sign", ">", 0.0))
        assertEquals(IntervalSplitHint("x", Math.nextDown(.5)), hint("round", "<", 1.0))
    }
}
