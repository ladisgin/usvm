package org.usvm.openscad

import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class IntervalComparisonProbeTest {
    private val difference = """["op","-",["var","x"],["var","y"]]"""

    private fun run(goal: String, boxes: Int = 1, contact: Boolean = true, mode: String = "interval") =
        CorpusMachine.analyze(JsonParser.parseString("""{
            "inputs":{"height":[0],"w":[0],"x":[0],"y":[0]},
            "continuousInputs":{"height":[4,8],"w":[10,20],
                "x":[1,${if (contact) 2.1 else 3}],"y":[${if (contact) 2.1 else 1},3]},
            "intervalMaxBoxes":$boxes, "intervalTraceLimit":16, "trigMode":"$mode", "goal":$goal
        }""").asJsonObject)

    @Test
    fun `an unresolved affine comparison gives one mixed probe including the current path guard`() {
        for (mode in listOf("interval", "taylor")) {
            for (expr in listOf("""["op","<",$difference,["lit",0]]""", """["op",">",["lit",0],$difference]""",
                    """["op","!",["op",">=",$difference,["lit",0]]]""",
                    """["op","<",["op","+",["var","x"],["lit",0]],["var","y"]]""")) {
                for (guard in listOf(false, true)) {
                    val goal = if (guard) """["op","||",["op","<",["var","height"],["lit",8]],$expr]""" else expr
                    val report = run(goal, mode = mode)
                    assertEquals("candidate", report["status"].asString, report.toString())
                    val witness = report.getAsJsonObject("inputs")
                    assertEquals(2.1, witness["x"].asDouble)
                    assertEquals(2.1, witness["y"].asDouble)
                    assertEquals(if (guard) 8.0 else 6.0, witness["height"].asDouble)
                    assertEquals(15.0, witness["w"].asDouble)
                    assertEquals(4, report.getAsJsonObject("metrics")["pointsChecked"].asInt)
                }
            }
        }
    }

    @Test
    fun `strict comparisons over identical domains can require opposite endpoints`() {
        for (op in listOf("<=", ">=", "==")) {
            val report = run("""["op","$op",["var","x"],["var","y"]]""", contact = false)
            assertEquals("candidate", report["status"].asString, report.toString())
            val witness = report.getAsJsonObject("inputs")
            assertEquals(setOf(1.0, 3.0), setOf(witness["x"].asDouble, witness["y"].asDouble))
            assertEquals(6.0, witness["height"].asDouble)
            assertEquals(4, report.getAsJsonObject("metrics")["pointsChecked"].asInt)
        }
    }

    @Test
    fun `the first split uses an unresolved operand and keeps both full children`() {
        fun check(value: Double) =
            run("""["op","!=",["op","+",["var","x"],["lit",0.25]],["lit",$value]]""", 3, contact = false)
        val unresolved = check(1.625)
        assertEquals("budget_exhausted", unresolved["status"].asString)
        val boxes = unresolved.getAsJsonArray("intervalTrace").map { it.asJsonObject }
            .filter { it["kind"].asString == "box" }.map { it.getAsJsonObject("inputs") }
        assertEquals(listOf("[1.0,3.0]", "[1.0,2.0]", "[2.0,3.0]"), boxes.map { it["x"].toString() })
        for (input in listOf("y", "height", "w")) {
            assertEquals(1, boxes.map { it[input] }.distinct().size)
        }
        val found = check(1.75)
        assertEquals("candidate", found["status"].asString)
        assertEquals(1.5, found.getAsJsonObject("inputs")["x"].asDouble)
        assertEquals(2, found.getAsJsonObject("metrics")["boxesChecked"].asInt)
    }
}
