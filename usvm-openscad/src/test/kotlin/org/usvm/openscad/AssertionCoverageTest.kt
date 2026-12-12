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
            assertFalse(exhausted.getAsJsonObject("assertionCoverage")["complete"].asBoolean)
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
