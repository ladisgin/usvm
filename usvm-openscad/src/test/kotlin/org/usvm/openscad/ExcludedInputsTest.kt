package org.usvm.openscad

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExcludedInputsTest {
    private fun analyze(exclusions: String, goal: String = """["lit",false]""", extra: String = "") =
        CorpusMachine.analyze(JsonParser.parseString(
            """{"inputs":{"x":[0,0,1],"y":[false,0]},"goal":$goal,"excludedInputs":$exclusions$extra}"""
        ).asJsonObject)

    @Test
    fun onlyTheCompleteTupleIsExcludedEvenWithDuplicateValues() {
        val exclusions = """[{"x":0,"y":false}]"""
        val witness = analyze(exclusions)
        assertEquals("candidate", witness["status"].asString)
        assertEquals(JsonParser.parseString("""{"x":0,"y":0}"""), witness["inputs"])
        val pass = analyze(exclusions, """["lit",true]""")
        val metrics = pass.getAsJsonObject("metrics")
        assertEquals(6, metrics["domainModels"].asInt)
        assertEquals(4, metrics["completedModels"].asInt)
    }

    @Test
    fun noRemainingModelsSkipsGoalAndReturnsNoWitness() {
        val all = """[{"x":0,"y":false},{"x":1,"y":false},{"x":0,"y":0},{"x":1,"y":0}]"""
        val result = analyze(all, """["unsupported","unreachable"]""")
        assertEquals("no_violation", result["status"].asString)
        assertEquals("No remaining input models", result["reason"].asString)
        assertEquals(0, result.getAsJsonObject("metrics")["steps"].asInt)
    }

    @Test
    fun validateInputNamesAndLiteralsBeforeExecution() {
        for (invalid in listOf("{}", "[1]", """[{"x":0}]""", """[{"x":0,"z":1}]""", """[{"x":{},"y":1}]""")) {
            assertFailsWith<IllegalArgumentException> { analyze(invalid) }
        }
        assertFailsWith<IllegalArgumentException> {
            analyze("""[{"x":0,"y":false}]""", extra = ""","continuousInputs":{"y":[0,1]}""")
        }
    }
}
