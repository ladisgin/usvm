package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IntervalPrecisionTest {
    private val x = """["var","x"]"""

    private fun check(goal: String, bounds: String, witness: Double? = null, probes: Int = 0) {
        for (mode in listOf("interval", "taylor")) {
            val program = JsonParser.parseString(
                """{"inputs":{"x":[0]},"continuousInputs":{"x":$bounds},"intervalMaxBoxes":1,
                    "trigMode":"$mode","goal":$goal}"""
            ).asJsonObject
            val result = CorpusMachine.analyze(program)
            val metrics = result.getAsJsonObject("metrics")
            assertEquals(if (witness == null) "no_violation" else "candidate", result["status"].asString, result.toString())
            assertEquals(1, metrics["boxesChecked"].asInt)
            assertEquals(probes, metrics["pointsChecked"].asInt, result.toString())
            if (witness != null) assertEquals(witness, result.getAsJsonObject("inputs")["x"].asDouble)
        }
    }

    private fun op(name: String, vararg args: Any?): Any? =
        intervalOperation(name, args.toList(), IntervalRealTheory, OrderFacts())

    @Test
    fun strictRemainderBoundSurvivesWrapping() {
        val remainder = """["op","%",$x,["lit",360]]"""
        val wrapped = """["op","%",["op","+",$remainder,["lit",360]],["lit",360]]"""
        for (expr in listOf(remainder, wrapped)) {
            check("""["op","<",$expr,["lit",360]]""", "[-360,720]")
            check("""["op","<",$expr,["lit",359]]""", "[358,360]", 359.0, 1)
        }
        val limit = Math.nextDown(360.0)
        val both = op("%", RealInterval(-720.0, 720.0), RealInterval(-360.0, -1.0))
        assertEquals(RealInterval(-limit, limit), both)
        for (v in listOf(-1.0, 1.0)) {
            val zero = op("%", RealInterval(v, v), Double.MIN_VALUE) as RealInterval
            assertEquals((v * 0.0).toRawBits(), zero.lower.toRawBits())
            assertEquals(zero.lower.toRawBits(), zero.upper.toRawBits())
        }
        assertFailsWith<IntervalRefinement> { op("%", RealInterval(1.0, 2.0), RealInterval(-1.0, 0.0)) }
    }

    @Test
    fun stepRoundingProvesExactScalingAndFindsTheMissedDecimalNeighbour() {
        fun rounded(k: Double) = """["op","*",["op","ceil",["op","/",$x,["lit",$k]]],["lit",$k]]"""
        val binary = rounded(0.25)
        val decimal = rounded(0.2)
        check("""["op",">=",$binary,$x]""", "[1,2]")
        check("""["op","<=",$x,$binary]""", "[1,2]")
        check("""["op",">",$binary,$x]""", "[1,2]", 1.5, 1)
        check("""["op",">=",$decimal,$x]""", "[1,2]", Math.nextUp(1.8), 4)
        check("""["op",">=",$decimal,$x]""", "[1.8,1.8000000000000005]", Math.nextUp(1.8), 1)
    }

    @Test
    fun stepRoundingDoesNotSurviveChangedOperandsOrUnderflow() {
        val a = AffineValue.input("x", RealInterval(1.0, 2.0))
        val b = AffineValue.input("y", a.bounds)
        val rounded = op("ceil", op("/", a, 0.25))
        val scaled = op("*", rounded, 0.25)
        assertFailsWith<IntervalRefinement> { op(">=", scaled, b) }
        assertFailsWith<IntervalRefinement> { op(">=", op("*", rounded, 0.2), a) }
        assertFailsWith<IntervalRefinement> { op(">=", op("-", scaled, 0.01), a) }
        // Even a power of two can lose a subnormal when scaling down.
        val goal = """["op",">=",["op","*",["op","ceil",["op","/",$x,["lit",2]]],["lit",2]],$x]"""
        check(goal, "[4.9e-324,1]", Double.MIN_VALUE, 2)
    }

    @Test
    fun doublingAndHalvingPreserveOnlyTheRepeatedInput() {
        val sum = """["op","+",$x,$x]"""
        check("""["op","==",["op","/",$sum,["lit",2]],$x]""", "[1,2]")
        check("""["op","==",["op","/",["op","+",$sum,["lit",2]],["lit",3]],$x]""", "[1,2]", 1.5, 1)
        val a = AffineValue.input("x", RealInterval(1.0, 2.0))
        val b = AffineValue.input("y", a.bounds)
        assertFailsWith<IntervalRefinement> { op("==", op("/", op("+", a, b), 2), a) }
        val huge = AffineValue.input("x", RealInterval(1.0, Double.MAX_VALUE))
        assertFailsWith<IntervalRefinement> { op("+", huge, huge) }
        assertFailsWith<IntervalRefinement> { op("*", huge, 2) }
        for (input in listOf(a, AffineValue.input("sub", RealInterval(Double.MIN_VALUE, 1e-310)))) {
            assertEquals(input, op("*", input, 1))
            assertEquals(input, op("*", 1, input))
            assertEquals(input, op("/", op("*", input, 2), 2))
            assertEquals(input, op("/", op("*", 2, input), 2))
        }
        assertFailsWith<IntervalRefinement> { op("==", op("/", op("*", a, 3), 3), a) }
    }

    @Test
    fun floorKeepsOnlyTheInputAndStrictBoundsKnownOnThisPath() {
        val a = AffineValue.input("x", RealInterval(1.0, 2.0))
        val b = AffineValue.input("y", a.bounds)
        val down = op("floor", a)
        assertEquals(true, op("<=", down, a))
        assertEquals(true, op(">=", a, down))
        assertEquals(false, op(">", down, a))
        assertEquals(false, op("<", a, down))
        assertFailsWith<IntervalRefinement> { op("<=", down, b) }
        assertFailsWith<IntervalRefinement> { op("<", down, a) }
        val facts = OrderFacts()
        val split = assertFailsWith<OrderSplit> { facts.compare("<", a, 2.0) }
        fun rounded(less: Boolean) = intervalOperation("floor", listOf(a), IntervalRealTheory, facts.assume(split, less))
        assertEquals(1.0, rounded(true))
        assertEquals(2.0, rounded(false))
    }

    @Test
    fun axialNormAndDotKeepTheSameRoundedSquare() {
        val vector = """["vec",$x,["lit",0]]"""
        val norm = """["op","norm",$vector]"""
        val denominator = """["op","*",$norm,$norm]"""
        fun angle(other: String) = """["op","<=",["op","acos",["op","/",["op","*",$vector,$other],$denominator]],["lit",0.001]]"""
        check("""["op","==",$norm,$x]""", "[1,2]")
        check("""["op","==",["op","/",$vector,$norm],["vec",["lit",1],["lit",0]]]""", "[1,2]")
        check(angle(vector), "[1,2]")
        check(angle("""["vec",["lit",0],$x]"""), "[1,2]", 1.5, 1)
        check("""["op","==",$norm,$x]""", "[1e-200,2e-200]", 1.5e-200, 1)
        check("""["op","==",$norm,$x]""", "[-2,-1]", -1.5, 1)
    }

    @Test
    fun unrelatedOrTransformedSquaresCannotCancel() {
        val a = AffineValue.input("x", RealInterval(1.0, 2.0))
        val b = AffineValue.input("y", a.bounds)
        val aa = op("*", a, a)
        val bb = op("*", b, b)
        assertNotEquals(aa, bb)
        // Concrete quotients at x = 1, y = 2 must remain possible.
        for ((other, expected) in listOf(bb to 0.25, op("-", aa) to -1.0,
                op("+", aa, 1) to 0.5, op("*", aa, 2) to 0.5)) {
            val range = requireNotNull(intervalBoundsOrNull(op("/", aa, other)))
            assertTrue(expected in range.lower..range.upper)
        }
        val tiny = AffineValue.input("x", RealInterval(1e-200, 2e-200))
        val tinySquare = op("*", tiny, tiny)
        assertFailsWith<IntervalRefinement> { op("/", tinySquare, tinySquare) }
        val extended = op("norm", listOf(a, 1.0))
        assertNotEquals(a, extended)
        assertTrue(requireNotNull(intervalBoundsOrNull(extended)).upper > 2.0)
    }
}
