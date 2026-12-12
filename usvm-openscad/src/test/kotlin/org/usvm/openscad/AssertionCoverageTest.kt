package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.math.BigInteger
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssertionCoverageTest {
    private val pass = """["lit",true]"""
    private val p = """["var","p"]"""
    private val check = """["assert",$pass,$pass,{"file":"example.scad","line":3}]"""

    private fun program(goal: String, inputs: String = """"p":[0,1,2,3]"""): JsonObject =
        JsonParser.parseString("""{"inputs":{$inputs},"goal":$goal,"assertionCoverage":true}""").asJsonObject

    @Test
    fun `overlapping visits to one site count input choices exactly once`() {
        val low = """["if",["op","<",$p,["lit",2]],$check,$pass]"""
        val high = """["if",["op",">",$p,["lit",0]],$check,$pass]"""
        val goal = """["let",[["a",$low],["b",$high]],$low]"""
        val input = program(goal)
        val result = CorpusMachine.analyze(input)
        assertEquals("no_violation", result["status"].asString)
        val coverage = result.getAsJsonObject("assertionCoverage")
        assertTrue(coverage["complete"].asBoolean)
        assertEquals(4, coverage["totalModels"].asInt)
        assertEquals(4, coverage["sites"].asJsonArray.single().asJsonObject["reachedModels"].asInt)
        input.addProperty("assertionCoverage", false)
        val disabled = CorpusMachine.analyze(input)
        input.remove("assertionCoverage")
        assertEquals(disabled, CorpusMachine.analyze(input))
        assertFalse(disabled.has("assertionCoverage"))
    }

    @Test
    fun `unreached locations include function defaults and shared expressions but exclude literal data`() {
        val hidden = """["assert",$pass,$pass,{"line":7}]"""
        val unused = """["assert",$pass,$pass,{"line":9}]"""
        val anonymous = """["assert",$pass,$pass]"""
        val goal = """["if",$pass,$check,["vec",$hidden,$anonymous,["lit",["assert",1,2,3]]]]"""
        val input = program(goal)
        input.add("expressions", JsonParser.parseString("""[$hidden,$unused]"""))
        input.add("functions", JsonParser.parseString(
            """{"f":{"params":[["p",["assert",$pass,$pass,{"line":11}]]],"body":$pass}}"""
        ))
        val result = CorpusMachine.analyze(input)
        val coverage = result.getAsJsonObject("assertionCoverage")
        assertTrue(coverage["complete"].asBoolean)
        val rows = coverage.getAsJsonArray("sites").map { it.asJsonObject }
        assertEquals(4, rows.size)
        assertEquals(mapOf(3 to 4, 7 to 0, 9 to 0, 11 to 0),
            rows.associate { it.getAsJsonObject("source")["line"].asInt to it["reachedModels"].asInt })
        input.remove("assertionCoverage")
        val plain = CorpusMachine.analyze(input)
        assertEquals(plain["metrics"], result["metrics"])
        assertFalse(plain.has("assertionCoverage"))
    }

    @Test
    fun `anonymous sites are distinct and unused axes have unbounded cardinality`() {
        val anonymous = """["assert",$pass,$pass]"""
        val inputs = (1..70).joinToString(",") { """"x$it":[0,1]""" }
        val input = program("""["let",[["a",$anonymous]],$anonymous]""", inputs)
        val coverage = CorpusMachine.analyze(input).getAsJsonObject("assertionCoverage")
        val expected = BigInteger.ONE.shiftLeft(70)
        assertEquals(expected, coverage["totalModels"].asBigInteger)
        val sites = coverage["sites"].asJsonArray
        assertEquals(2, sites.size())
        for (site in sites) {
            assertTrue(site.asJsonObject["source"].isJsonNull)
            assertEquals(expected, site.asJsonObject["reachedModels"].asBigInteger)
        }
    }

    @Test
    fun `resource exhaustion and unsupported statements yield partial coverage`() {
        val input = program("""["let",[["a",$check]],["unsupported","example"]]""")
        val result = CorpusMachine.analyze(input)
        assertEquals("unsupported", result["status"].asString)
        val coverage = result.getAsJsonObject("assertionCoverage")
        assertFalse(coverage["complete"].asBoolean)
        assertEquals(4, coverage["sites"].asJsonArray.single().asJsonObject["reachedModels"].asInt)
        for (key in listOf("maxNodes", "maxSteps")) {
            input.add("limits", JsonObject().apply { addProperty(key, 1) })
            val exhausted = CorpusMachine.analyze(input)
            assertEquals("budget_exhausted", exhausted["status"].asString)
            val partial = exhausted.getAsJsonObject("assertionCoverage")
            assertFalse(partial["complete"].asBoolean)
            assertEquals(0, partial.getAsJsonArray("sites").single().asJsonObject["reachedModels"].asInt)
        }
    }

    @Test
    fun `reject nonboolean requests and continuous coverage`() {
        val input = program(check, """"p":[0]""")
        input.addProperty("assertionCoverage", "true")
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(input) }
        input.addProperty("assertionCoverage", true)
        input.add("continuousInputs", JsonParser.parseString("""{"p":[1,3]}"""))
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(input) }
    }
}
