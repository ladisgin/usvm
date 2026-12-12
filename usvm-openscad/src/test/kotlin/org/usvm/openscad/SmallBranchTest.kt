package org.usvm.openscad

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SmallBranchTest {
    private fun run(yes: Boolean, no: Boolean, first: Boolean = true, x: String = "0,1,2") =
        CorpusMachine.analyze(JsonParser.parseString("""{
            "inputs":{"unused":[0,1,2,3],"x":[$x]}, "smallBranchFirst":$first,
            "goal":["if",["op","==",["var","x"],["lit",0]],["lit",$yes],["lit",$no]]
        }""").asJsonObject)

    @Test
    fun priorityCountsChoicesIncludingDuplicatesAndSkippedAxes() {
        val normal = run(false, true, first = false)
        val small = run(false, true)
        assertEquals(normal["inputs"], small["inputs"])
        assertEquals(8, normal.getAsJsonObject("metrics")["completedModels"].asInt)
        assertEquals(0, small.getAsJsonObject("metrics")["completedModels"].asInt)
        assertEquals(0, run(false, false).getAsJsonObject("inputs")["x"].asInt)
        assertEquals(1, run(false, false, x = "0,0,1,2").getAsJsonObject("inputs")["x"].asInt)
        assertEquals(1, run(false, false, x = "0,0,1").getAsJsonObject("inputs")["x"].asInt)
    }

    @Test
    fun backtracksToTheLargerBranch() {
        val failed = run(true, false)
        assertEquals("candidate", failed["status"].asString)
        assertEquals(4, failed.getAsJsonObject("metrics")["completedModels"].asInt)
        assertEquals(run(true, true, first = false), run(true, true))
    }

    @Test
    fun rejectsIncompatibleQueries() {
        for (extra in listOf(""""observeEcho":true""", """"observeEcho":{}""", """"observeEcho":null""", """"continuousInputs":{"x":[0,1]}""")) {
            val ir = JsonParser.parseString("""{"inputs":{"x":[0]},"smallBranchFirst":true,
                "goal":["lit",true],$extra}""").asJsonObject
            assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(ir) }
        }
    }
}
