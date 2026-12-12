package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.usvm.approximation.AngleUnit
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealTheoryBackend
import org.usvm.approximation.TrigonometricFunction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IntervalMachineTest {
    private val angle = """["var","angle"]"""
    private val sine = """["op","sin",$angle]"""

    private fun program(goal: String, bounds: String = "[0,180]"): JsonObject = JsonParser.parseString(
        """{"inputs":{"angle":[0],"enabled":[false,true]},"continuousInputs":{"angle":$bounds},"goal":$goal}"""
    ).asJsonObject

    @Test
    fun unrecognizedPredicateCannotBeFoldedAsATypeTest() {
        val report = CorpusMachine.analyze(program("""["op","!",["op","is_unsupported",["op","str",$angle]]]"""))
        assertTrue(report["status"].asString != "no_violation", report.toString())
    }

    @Test
    fun realInputsAreDistinctFromUndefOnTheWholeDomain() {
        val undef = """["lit",null]"""
        for (args in listOf("$angle,$undef", "$undef,$angle")) {
            val report = CorpusMachine.analyze(program("""["op","!=",$args]"""))
            assertEquals("no_violation", report["status"].asString, report.toString())
            val inverse = CorpusMachine.analyze(program("""["op","!",["op","==",$args]]"""))
            assertEquals("no_violation", inverse["status"].asString, inverse.toString())
            for (result in listOf(report, inverse)) {
                assertEquals(0, result["metrics"].asJsonObject["pointsChecked"].asInt)
            }
        }
    }

    @Test
    fun intervalVectorScalingKeepsDivisionOrderAndNestedShape() {
        val x = AffineValue.input("x", org.usvm.approximation.RealInterval(2.0, 3.0))
        val nested = listOf(listOf(6.0), -2.0)
        fun result(op: String, left: Any, right: Any): List<*> =
            intervalOperation(op, listOf(left, right), IntervalRealTheory, OrderFacts()) as List<*>
        fun checkRange(value: Any?, low: Double, high: Double) {
            val range = requireNotNull(intervalBoundsOrNull(value))
            assertEquals(low, range.lower, 1e-12)
            assertEquals(high, range.upper, 1e-12)
        }
        for (product in listOf(result("*", nested, x), result("*", x, nested))) {
            checkRange((product.first() as List<*>).single(), 12.0, 18.0)
            checkRange(product.last(), -6.0, -4.0)
        }
        checkRange((result("/", nested, x).first() as List<*>).single(), 2.0, 3.0)
        checkRange((result("/", x, nested).first() as List<*>).single(), 2.0 / 6.0, 0.5)
    }

    @Test
    fun nestedVectorSumsAndDifferencesPreserveAffineLeavesAndNativeShape() {
        val x = AffineValue.input("x", org.usvm.approximation.RealInterval(4.0, 9.0))
        val a = listOf(listOf(x, 2.0, x), listOf(2.0), true, 4.0)
        val b = listOf(listOf(1.0, 3.0), x, x)
        for (op in listOf("+", "-")) {
            val actual = intervalOperation(op, listOf(a, b), IntervalRealTheory, OrderFacts()) as List<*>
            assertEquals(3, actual.size)
            val nested = actual[0] as List<*>
            assertEquals(2, nested.size)
            assertEquals(if (op == "+") 5.0 else -1.0, nested[1])
            val value = nested[0] as AffineValue
            assertEquals(x.coefficients, value.coefficients)
            assertEquals(if (op == "+") 5.0 else 3.0, value.bounds.lower, 1e-12)
            assertEquals(if (op == "+") 10.0 else 8.0, value.bounds.upper, 1e-12)
            assertEquals(listOf(null, null), actual.drop(1))
        }
    }

    @Test
    fun vectorEqualityChecksShapesTypesAndEachNumericLeaf() {
        val pair = """["vec",["vec",$angle],["lit",false]]"""
        val singleton = """["vec",["vec",$angle]]"""
        val reversedTypes = """["vec",["vec",["lit",true]],$angle]"""
        val zeros = """["op","*",["lit",0],$singleton]"""
        for (goal in listOf("""["op","==",$pair,$pair]""", """["op","!=",$pair,$singleton]""",
            """["op","!=",$pair,$reversedTypes]""", """["op","==",$zeros,["lit",[[0]]]]""")) {
            val result = CorpusMachine.analyze(program(goal, "[4,9]"))
            assertEquals("no_violation", result["status"].asString, result.toString())
            assertEquals(0, result["metrics"].asJsonObject["pointsChecked"].asInt)
        }
        val independent = program("""["op","==",["vec",$angle],["vec",["op","-",["lit",13],$angle]]]""", "[4,9]")
        val result = CorpusMachine.analyze(independent)
        assertEquals("candidate", result["status"].asString)
        val x = result["inputs"].asJsonObject["angle"].asDouble
        assertTrue(x != 13.0 - x)
    }

    @Test
    fun aLaterMismatchDecidesNestedVectorEqualityDespiteAnUnknownLeaf() {
        val uncertain = org.usvm.approximation.RealInterval(4.0, 9.0)
        val x = AffineValue.input("x", uncertain)
        fun compare(op: String, a: Any, b: Any) = intervalOperation(op, listOf(a, b), IntervalRealTheory, OrderFacts())
        for (op in listOf("==", "!=")) {
            for (unknown in listOf(uncertain, x)) {
                val left = listOf(listOf(unknown), listOf(-4))
                val right = listOf(listOf(6), listOf(4))
                assertEquals(op == "!=", compare(op, left, right))
                assertEquals(op == "!=", compare(op, right, left))
            }
            assertFailsWith<IntervalRefinement> { compare(op, listOf(listOf(uncertain)), listOf(listOf(6))) }
            assertFailsWith<OrderSplit> { compare(op, listOf(listOf(x)), listOf(listOf(6))) }
        }
    }

    @Test
    fun listComparisonsDistinguishClosureIdentityFromMatchingBodies() {
        val span = org.usvm.approximation.RealInterval(4.0, 9.0)
        val closure = FunctionValue("f", emptyMap())
        val different = FunctionValue("f", emptyMap())
        fun compare(a: List<*>, b: List<*>) = intervalOperation("==", listOf(a, b), IntervalRealTheory, OrderFacts())
        assertEquals(false, compare(listOf(listOf(span, closure)), listOf(listOf(6, different))))
        assertFailsWith<IntervalRefinement> {
            compare(listOf(closure, span), listOf(closure, 6))
        }
        assertEquals(false, compare(listOf(span, 1, closure), listOf(6, 2, closure)))
    }

    @Test
    fun equalRealInputsKeepTheFirstOperandInBothExtrema() {
        val range = org.usvm.approximation.RealInterval(1.0, 3.0)
        val x = AffineValue.input("x", range)
        val y = AffineValue.input("y", range)
        val facts = OrderFacts()
        val equality = assertFailsWith<OrderSplit> { facts.compare("==", x, y) }
        val equal = facts.assume(equality, true)
        for (op in listOf("min", "max")) {
            assertEquals(x, intervalOperation(op, listOf(x, y), IntervalRealTheory, equal))
            assertEquals(y, intervalOperation(op, listOf(y, x), IntervalRealTheory, equal))
        }
    }

    @Test
    fun realMinAndMaxEncloseVariableAndConstantProfiles() {
        for ((op, comparison, other) in listOf(Triple("max", ">=", "[\"lit\",2]"),
            Triple("min", "<=", "[\"lit\",2]"))) {
            for (arguments in listOf("$angle,$other", """["vec",$other,$angle]""")) {
                val report = CorpusMachine.analyze(program("""["op","$comparison",["op","$op",$arguments],$other]"""))
                assertEquals("no_violation", report["status"].asString, report.toString())
                assertEquals(0, report["metrics"].asJsonObject["pointsChecked"].asInt)
            }
        }
    }

    @Test
    fun minAndMaxPreserveADominantInputAndFindWitnessesAcrossAnOverlap() {
        val reflected = """["op","-",["lit",10],$angle]"""
        for ((op, far) in listOf("max" to 3, "min" to 7)) {
            for (vector in listOf(false, true)) {
                fun selected(other: String): String {
                    val args = if (vector) """["vec",$angle,$other]""" else "$other,$angle"
                    return """["op","$op",$args]"""
                }
                fun equality(left: String, right: String): JsonObject {
                    val input = program("""["op","==",$left,$right]""", "[4,6]")
                    input.addProperty("intervalMaxBoxes", 1)
                    return CorpusMachine.analyze(input)
                }
                val dominant = equality(selected("""["lit",$far]"""), angle)
                assertEquals("no_violation", dominant["status"].asString, dominant.toString())
                assertEquals(1, dominant["metrics"].asJsonObject["boxesChecked"].asInt)
                assertEquals(0, dominant["metrics"].asJsonObject["pointsChecked"].asInt)
                for (operand in listOf(angle, reflected)) {
                    val overlap = equality(selected(reflected), operand)
                    assertEquals("candidate", overlap["status"].asString, overlap.toString())
                    val x = overlap["inputs"].asJsonObject["angle"].asDouble
                    val extremum = if (op == "max") maxOf(x, 10 - x) else minOf(x, 10 - x)
                    assertTrue(extremum != if (operand == angle) x else 10 - x)
                }
            }
        }
    }

    @Test
    fun intervalGuardFindsAnInteriorWitnessWithAnIndependentFiniteChoice() {
        val guard = """["if",["var","enabled"],["op","<",$sine,["lit",0.99]],["lit",true]]"""
        val report = CorpusMachine.analyze(program("""["assert",$guard,["lit",true],{"line":5}]"""))
        assertEquals("candidate", report["status"].asString)
        assertEquals("assertion", report["reason"].asString)
        assertEquals(5, report["source"].asJsonObject["line"].asInt)
        assertEquals(90.0, report["inputs"].asJsonObject["angle"].asDouble)
        assertTrue(report["inputs"].asJsonObject["enabled"].asBoolean)
    }

    @Test
    fun trigBackendCertifiesAWholeIntervalWithoutPointEvaluation() {
        var calls = 0
        val theory = RealTheoryBackend { op, unit, argument ->
            calls++
            assertEquals(TrigonometricFunction.SIN, op)
            assertEquals(AngleUnit.DEGREES, unit)
            IntervalRealTheory.enclose(op, unit, argument)
        }
        val report = CorpusMachine.analyze(program("""["op","<=",$sine,["lit",1]]"""), theory)
        assertEquals("no_violation", report["status"].asString)
        assertEquals(1, calls)
        assertEquals(1, report["metrics"].asJsonObject["boxesChecked"].asInt)
        assertEquals(0, report["metrics"].asJsonObject["pointsChecked"].asInt)
    }

    @Test
    fun aDeclinedTheoryCertificateIsInconclusiveDespitePassingPointChecks() {
        val declined = RealTheoryBackend { _, _, _ -> throw UnsupportedOperationException("uncertified sin") }
        val report = CorpusMachine.analyze(program("""["op","<=",$sine,["lit",1]]"""), declined)
        assertEquals("unsupported", report["status"].asString)
        assertEquals("uncertified sin", report["reason"].asString)
        assertTrue(report["metrics"].asJsonObject["pointsChecked"].asLong > 0)
    }

    @Test
    fun successfulConcreteSamplesCannotResolveAnUnsupportedBox() {
        // str is a discrete formatting operation. All concrete points produce a string,
        // but formatting an interval as a string would erase its uncertainty.
        val expr = """["op","is_string",["op","str",["vec",$angle]]]"""
        val report = CorpusMachine.analyze(program(expr))
        assertEquals("unsupported", report["status"].asString)
        assertTrue(report["metrics"].asJsonObject["pointsChecked"].asInt > 0)
    }

    @Test
    fun exhaustedRealBoxAndInstructionBudgetsStayIncomplete() {
        // Independent nonlinear enclosures still require subdivision.
        val identity = program("""["op","==",$sine,$sine]""")
        identity.addProperty("intervalMaxBoxes", 2)
        val budget = CorpusMachine.analyze(identity)
        assertEquals("budget_exhausted", budget["status"].asString)
        assertEquals(2, budget["metrics"].asJsonObject["boxesChecked"].asInt)
        identity.add("limits", JsonParser.parseString("""{"maxSteps":1}"""))
        val steps = CorpusMachine.analyze(identity)
        assertEquals("budget_exhausted", steps["status"].asString)
        assertEquals(1, steps["metrics"].asJsonObject["steps"].asInt)
    }

    @Test
    fun derivedWallThicknessAndOrderedGuardsAreProvedWithoutSampling() {
        val outer = """["op","+",$angle,["lit",2]]"""
        val gap = """["op","-",$outer,$angle]"""
        val wall = program("""["op",">",$gap,["lit",1.99]]""", "[4,800]")
        val other = """["var","hole"]"""
        val order = program("""["if",["op","<",$angle,$other],["op","<=",$angle,$other],["op","<=",$other,$angle]]""")
        order["inputs"].asJsonObject.add("hole", JsonParser.parseString("[0]"))
        order["continuousInputs"].asJsonObject.add("hole", JsonParser.parseString("[0,180]"))
        val threshold = program("""["if",["op",">",$angle,["lit",60]],["op",">",$angle,["lit",59]],["lit",true]]""")
        for (input in listOf(wall, order, threshold)) {
            input.addProperty("intervalMaxBoxes", 1)
            val result = CorpusMachine.analyze(input)
            assertEquals("no_violation", result["status"].asString, result.toString())
            assertEquals(1, result["metrics"].asJsonObject["boxesChecked"].asInt)
            assertEquals(0, result["metrics"].asJsonObject["pointsChecked"].asInt)
        }
    }

    @Test
    fun roundingLossAndStrictEqualityBoundaryRemainFeasible() {
        val rounded = """["op","+",$angle,["lit",1]]"""
        val absorbed = program("""["op",">",$rounded,$angle]""", "[9007199254740992,9007199254740994]")
        val equality = program("""["if",["op","<",$angle,["lit",90]],["lit",true],["op",">",$angle,["lit",90]]]""")
        for ((input, witness) in listOf(absorbed to 9007199254740992.0, equality to 90.0)) {
            val result = CorpusMachine.analyze(input)
            assertEquals("candidate", result["status"].asString)
            assertEquals(witness, result["inputs"].asJsonObject["angle"].asDouble)
        }
    }

    @Test
    fun rejectsAmbiguousTaylorSettingsInMachineIr() {
        val input = program("""["lit",true]""")
        input.addProperty("taylorTerms", 2)
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(input) }
        input.addProperty("trigMode", "taylor")
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(input, IntervalRealTheory) }
        for (invalid in listOf("0", "13", "2.5", "null", "true", "\"3\"")) {
            input.add("taylorTerms", JsonParser.parseString(invalid))
            assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(input) }
        }
    }

    @Test
    fun rejectsMalformedContinuousInput() {
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program("""["lit",true]""", "[4,2]")) }
        for (bounds in listOf("[1e-400,1e-400]", "[9007199254740993.0,9007199254740993e0]",
                              "[9007199254740993,9007199254740993]", "[0.10000000000000000001,0.1]")) {
            assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program("""["lit",true]""", bounds)) }
        }
        val malformed = program("""["lit",true]""")
        malformed.add("continuousInputs", JsonParser.parseString("""{"enabled":[0,1]}"""))
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(malformed) }
    }
}
