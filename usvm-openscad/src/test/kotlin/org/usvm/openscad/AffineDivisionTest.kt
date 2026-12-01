package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AffineDivisionTest {
    private val x = """["var","x"]"""

    private fun check(goal: String, bounds: String): JsonObject {
        val program = JsonParser.parseString(
            """{"inputs":{"x":[0]},"continuousInputs":{"x":$bounds},"intervalMaxBoxes":1,"goal":$goal}"""
        ).asJsonObject
        return CorpusMachine.analyze(program)
    }

    @Test
    fun productsAndQuotientsByTheSameConstantKeepTheirOrderAcrossTheBox() {
        for ((c, op) in listOf(0.7071067811865475 to "<", -0.7071067811865475 to ">")) {
            val product = """["op","*",$x,["lit",$c]]"""
            val quotient = """["op","/",$x,["lit",$c]]"""
            val goal = """["op","&&",["op","$op",$product,$quotient],["op",">=",$product,$product]]"""
            val report = check(goal, "[4,9]")
            assertEquals("no_violation", report["status"].asString, report.toString())
            assertEquals(0, report.getAsJsonObject("metrics")["pointsChecked"].asInt)
        }
    }

    @Test
    fun multiplyingByARoundedReciprocalCanDifferFromDivision() {
        val goal = """["op","==",["op","/",$x,["lit",10]],["op","*",$x,["lit",0.1]]]"""
        val report = check(goal, "[2,4]")
        assertEquals("candidate", report["status"].asString, report.toString())
        val witness = report.getAsJsonObject("inputs")["x"].asDouble
        assertTrue(witness / 10.0 != witness * 0.1)
    }

    @Test
    fun cancelledTermsDoNotEraseEarlierRounding() {
        val twice = """["op","-",["op","+",$x,["lit",1]],["lit",1]]"""
        val once = """["op","*",$x,["lit",1]]"""
        val report = check("""["op","==",$twice,$once]""", "[9007199254740992,9007199254740996]")
        assertEquals("candidate", report["status"].asString, report.toString())
        val witness = report.getAsJsonObject("inputs")["x"].asDouble
        assertTrue((witness + 1.0) - 1.0 != witness)
    }

    @Test
    fun anOverflowingReciprocalFallsBackToTheFiniteQuotientInterval() {
        val tiny = Double.MIN_VALUE
        val x = AffineValue.input("tiny", RealInterval(tiny, 2 * tiny))
        val result = intervalOperation("/", listOf(x, tiny), IntervalRealTheory, OrderFacts())
        val bounds = assertIs<RealInterval>(result)
        assertTrue(bounds.lower <= 1 && bounds.upper >= 2)
    }
}
