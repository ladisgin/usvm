package org.usvm.openscad

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LiteralChoiceTest {
    private fun run(goal: String, choices: String = "1,0", merge: Boolean = true) =
        CorpusMachine.analyze(JsonParser.parseString("""{
            "inputs":{"x":[$choices]},"mergeLiteralIf":$merge,"goal":$goal
        }""").asJsonObject)

    @Test
    fun selectsByScadTruthAndPreservesTheOuterGuard() {
        val choice = """["if",["var","x"],["lit",5],["lit",2]]"""
        val goal = """["if",["op","is_undef",["var","x"]],["lit",true],
            ["op","==",["op","==",$choice,["lit",2]],["op","!",["var","x"]]]]"""
        val r = run(goal, """null,0,1,true,false,"","n",[],[3]""")
        assertEquals("no_violation", r["status"].asString)
        assertEquals(9, r.getAsJsonObject("metrics")["completedModels"].asInt)
        assertEquals(1, r.getAsJsonObject("metrics")["forks"].asInt)
    }

    @Test
    fun conditionStillChecksAssertionsAndInactiveEffectsRemainLazy() {
        val assertion = """["assert",["var","x"],["lit",true],{"line":7}]"""
        val r = run("""["if",$assertion,["lit",5],["lit",2]]""")
        assertEquals(7, r.getAsJsonObject("source")["line"].asInt)
        assertEquals(1, r.getAsJsonObject("metrics")["assertionChecks"].asInt)
        val lazy = """["if",["lit",true],["lit",2],["unsupported","inactive"]]"""
        assertEquals("no_violation", run(lazy)["status"].asString)
        val short = """["op","||",["lit",true],["if",$assertion,["lit",5],["lit",2]]]"""
        assertEquals(0, run(short).getAsJsonObject("metrics")["assertionChecks"].asInt)
    }

    @Test
    fun firstWitnessMayChangeOnlyWhenEnabled() {
        val goal = """["op","<=",["if",["var","x"],["lit",5],["lit",2]],["lit",1]]"""
        assertEquals(0, run(goal, merge = false).getAsJsonObject("inputs")["x"].asInt)
        assertEquals(1, run(goal).getAsJsonObject("inputs")["x"].asInt)
        val extra = """{"inputs":{},"goal":["lit",true],"mergeLiteralIf":true,"observeEcho":true}"""
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(JsonParser.parseString(extra).asJsonObject) }
    }
}
