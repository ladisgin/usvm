package org.usvm.openscad

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class IndependentImportTest {
    private fun program(goal: String) = JsonParser.parseString(
        """{"inputs":{},"goal":$goal,"idealCsgContract":{"kind":"nonempty","dimension":3}}"""
    ).asJsonObject

    @Test
    fun importInstructionsRequireSpatialAnalysis() {
        for (node in listOf(
            """["missing_import","missing",{}]""",
            """["missing_import","missing",{},"part.stl"]""",
            """["computed_import",["lit","part.svg"],{}]""",
        )) {
            val ir = program(node)
            validateMachineIr(ir)
            ir.remove("idealCsgContract")
            assertFailsWith<IllegalArgumentException> { validateMachineIr(ir) }
        }
    }

    @Test
    fun validateTheExpressionAndSourceEvenBeforeExecution() {
        for (node in listOf(
            """["computed_import",["invalid"],{}]""",
            """["computed_import",["lit","part.stl"],false]""",
            """["computed_import",["lit","part.stl"],{},"other.stl"]""",
            """["missing_import","error",{},false]""",
            """["missing_import","error",{},"x\u0000.stl"]""",
            """["missing_import","error",{},"no.bad"]""",
        )) assertFailsWith<IllegalArgumentException> { validateMachineIr(program(node)) }
    }

    @Test
    fun rejectInvalidComputedNamesAtTheirOwnSourceLocation() {
        for (value in listOf("null", "1", "\"\"", "\"x\\u0000.stl\"")) {
            val report = CorpusMachine.analyze(program("""["computed_import",["lit",$value],{"line":12}]"""))
            assertEquals("inconclusive", report["status"].asString)
            assertEquals("Expected an import filename", report["reason"].asString)
            assertEquals(12, report["source"].asJsonObject["line"].asInt)
        }
    }
}
