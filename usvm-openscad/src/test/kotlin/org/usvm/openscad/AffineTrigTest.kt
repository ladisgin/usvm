package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import org.usvm.approximation.RealTheoryBackend
import java.math.BigDecimal
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AffineTrigTest {
    private val x = """["var","x"]"""
    private val slope = Math.toRadians(1.0) * kotlin.math.sqrt(0.75)

    private fun analyze(goal: String, backend: RealTheoryBackend = IntervalRealTheory): JsonObject {
        val program = JsonParser.parseString(
            """{"inputs":{"x":[0]},"continuousInputs":{"x":[-0.05,0.05]},"intervalMaxBoxes":1,"goal":$goal}"""
        ).asJsonObject
        return CorpusMachine.analyze(program, backend)
    }

    private fun nearTangent(op: String, tolerance: Double, delta: String = x): String {
        val center = if (op == "sin") 30 else 60
        val derivative = if (op == "sin") slope else -slope
        val actual = """["op","$op",["op","+",["lit",$center],$delta]]"""
        val linear = """["op","+",["lit",0.5],["op","*",["lit",$derivative],$x]]"""
        return """["op","<",["op","abs",["op","-",$actual,$linear]],["lit",$tolerance]]"""
    }

    @Test
    fun degreeSlopesCancelTheSharedVariableInOneBox() {
        for (op in listOf("sin", "cos")) {
            val report = analyze(nearTangent(op, 2e-6))
            assertEquals("no_violation", report["status"].asString, report.toString())
            val metrics = report["metrics"].asJsonObject
            assertEquals(1, metrics["boxesChecked"].asInt)
            assertEquals(0, metrics["pointsChecked"].asInt)
        }
    }

    @Test
    fun curvatureCannotBeDiscardedAtTheCenter() {
        for (op in listOf("sin", "cos")) {
            val report = analyze(nearTangent(op, 1e-8))
            assertEquals("candidate", report["status"].asString, report.toString())
            val v = report["inputs"].asJsonObject["x"].asDouble
            val actual = if (op == "sin") StrictMath.sin(Math.toRadians(30 + v))
                else StrictMath.cos(Math.toRadians(60 + v))
            val linear = 0.5 + (if (op == "sin") slope else -slope) * v
            assertTrue(abs(actual - linear) >= 1e-8)
        }
    }

    @Test
    fun previousRoundingSurvivesTheTrigCall() {
        // At x = 0.05 the rounded shift by 2^48 recovers 0.0625 instead of x.
        val shift = """["lit",281474976710656]"""
        val rounded = """["op","-",["op","+",$x,$shift],$shift]"""
        val report = analyze(nearTangent("sin", 2e-6, rounded))
        assertEquals("candidate", report["status"].asString, report.toString())
    }

    @Test
    fun tangentStillUsesTheIntervalBackend() {
        val bounds = RealInterval(29.95, 30.05)
        val arg = AffineValue.input("x", bounds)
        assertEquals(bounds.tanDegrees(), intervalOperation("tan", listOf(arg), IntervalRealTheory, OrderFacts()))
    }

    @Test
    fun correlatedBoundsAreSafeAcrossExtremaAndLargeArgumentReduction() {
        val ranges = listOf(
            RealInterval(-45.0, 45.0), RealInterval(89.99, 90.01),
            RealInterval(-361.0, -359.0), RealInterval(360.0, 360.0000001),
            RealInterval(68_719_476_735.0, 68_719_476_736.0),
        )
        for (op in listOf("sin", "cos")) for (bounds in ranges) {
            val arg = AffineValue.input("x", bounds)
            val result = intervalOperation(op, listOf(arg), IntervalRealTheory, OrderFacts()) as AffineValue
            val input = requireNotNull(arg.input)
            assertEquals(null, result.input)
            assertEquals(null, result.origin)
            assertTrue(!result.sameRoundedValue(result))
            for (i in 0..64) {
                val x = bounds.lower + (bounds.upper - bounds.lower) * i / 64.0
                val concrete = (ValueOperations.apply(op, listOf(x)) as Number).toDouble()
                val linear = result.offset + result.coefficients.getValue(input) * BigDecimal(x)
                assertTrue((BigDecimal(concrete) - linear).abs() <= result.error)
                assertTrue(concrete in result.bounds.lower..result.bounds.upper)
            }
        }
    }

    @Test
    fun dividedSineCannotMasqueradeAsTheOriginalInput() {
        val input = AffineValue.input("x", RealInterval(1.0, 2.0))
        val facts = OrderFacts()
        val sine = intervalOperation("sin", listOf(input), IntervalRealTheory, facts)
        val result = intervalOperation("/", listOf(sine, input), IntervalRealTheory, facts)
        val ratio = requireNotNull(intervalBoundsOrNull(result))
        assertTrue(StrictMath.sin(Math.toRadians(1.0)) in ratio.lower..ratio.upper)
        assertTrue(ratio.upper < 1.0)
    }

    @Test
    fun guardCanNarrowALongArcWithoutChangingTheInputSymbol() {
        val angle = AffineValue.input("angle", RealInterval(0.0, 180.0))
        val root = OrderFacts()
        val split = assertFailsWith<OrderSplit> { root.compare("<=", angle, 0.05) }
        val narrow = root.assume(split, true)
        val result = intervalOperation("sin", listOf(angle), IntervalRealTheory, narrow) as AffineValue
        assertEquals(setOf(requireNotNull(angle.input)), result.coefficients.keys)
        assertTrue(result.bounds.upper < 0.001)
        val other = intervalOperation("sin", listOf(angle), IntervalRealTheory, root.assume(split, false))
        assertEquals(1.0, (other as RealInterval).upper)
    }

    @Test
    fun longArcsAndOtherTheoriesKeepTheirOrdinaryEnclosure() {
        val wide = RealInterval(-70.0, 70.0)
        val arg = AffineValue.input("x", wide)
        assertEquals(wide.cosDegrees(), intervalOperation("cos", listOf(arg), IntervalRealTheory, OrderFacts()))
        val narrow = AffineValue.input("x", RealInterval(1.0, 2.0))
        var calls = 0
        val constant = RealInterval(-1.0, 1.0)
        val backend = RealTheoryBackend { _, _, _ ->
            calls++
            constant
        }
        assertEquals(constant, intervalOperation("sin", listOf(narrow), backend, OrderFacts()))
        assertEquals(1, calls)
    }

    @Test
    fun smallAnglesCannotBypassADeclinedTheoryCertificate() {
        val declined = RealTheoryBackend { _, _, _ -> throw UnsupportedOperationException("uncertified") }
        val report = analyze(nearTangent("sin", 2e-6), declined)
        assertEquals("unsupported", report["status"].asString, report.toString())
    }
}
