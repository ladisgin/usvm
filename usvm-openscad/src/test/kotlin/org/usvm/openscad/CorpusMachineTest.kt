package org.usvm.openscad

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CorpusMachineTest {
    private fun run(goal: String, inputs: String = """{"x":[0,1,2,3]}""", functions: String = "{}", limits: String = "{}") =
        CorpusMachine.analyze(JsonParser.parseString("""{"inputs":$inputs,"functions":$functions,"goal":$goal,"limits":$limits}""").asJsonObject)

    @Test
    fun commaInAnIrLabelDoesNotSelectSeveralBindings() {
        val input = """{"inputs":{},"goal":["call","f",[["x,y",["lit",true]]]],
            "functions":{"f":{"params":[["x,y",null]],"body":["var","x,y"]}},
            "legacyBindingOrders":{"x,y":["y","x"]}}"""
        assertEquals("no_violation", CorpusMachine.analyze(JsonParser.parseString(input).asJsonObject)["status"].asString)
    }

    @Test
    fun bindingMapRequiresAPermutation() {
        for (order in listOf("""["a","a"]""", """["b"]""", """["b","c"]""", """["a",0]""")) {
            val input = """{"inputs":{},"goal":["lit",true],"legacyBindingOrders":{"a,b":$order}}"""
            assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(JsonParser.parseString(input).asJsonObject) }
        }
    }

    @Test
    fun machineInputAcceptsDeepLibraryExpressionsAndReportsItsOwnNestingBudget() {
        fun document(depth: Int) = """{"inputs":{},"goal":""" + """["if",["lit",true],""".repeat(depth) +
            """["lit",true]""" + """,["lit",false]]""".repeat(depth) + "}"
        val program = readMachineIr(document(400).reader())
        assertEquals("no_violation", CorpusMachine.analyze(program)["status"].asString)
        assertFailsWith<MachineIrDepthExceeded> { readMachineIr(document(MACHINE_IR_NESTING_LIMIT + 1).reader()) }
        assertFailsWith<JsonParseException> { readMachineIr((document(1) + "{}").reader()) }
    }

    @Test
    fun unsupportedGeometryOnlyStopsItsFeasibleBranch() {
        val shape = """["op","geom_node",["lit","import"],["lit",[]],["lit",[]],["lit",[]]]"""
        val check = """["op","geom_check",["lit","{}"],$shape]"""
        assertEquals("unsupported", run(check)["status"].asString)
        val report = run("""["if",["op","==",["var","x"],["lit",0]],$check,["lit",false]]""")
        assertEquals("candidate", report["status"].asString)
        assertTrue(report["inputs"].asJsonObject["x"].asInt > 0)
        assertEquals(0, report["metrics"].asJsonObject["geometryEvaluations"].asInt)
    }

    @Test
    fun branchesAndKeepsAnAssertionSourceAndModel() {
        val result = run("""["if",["op","<",["var","x"],["lit",2]],["lit",true],
            ["assert",["op","!=",["var","x"],["lit",3]],["lit",true],{"line":42}]]""")
        assertEquals("candidate", result["status"].asString)
        assertEquals("assertion", result["reason"].asString)
        assertEquals(3, result["inputs"].asJsonObject["x"].asInt)
        assertEquals(42, result["source"].asJsonObject["line"].asInt)
        assertEquals(1, result["metrics"].asJsonObject["forks"].asInt)
    }

    @Test
    fun recursiveCallsResumeOnIndependentPaths() {
        val funcs = """{"sum":{"params":[["v",null]],"body":["if",["op","<",["var","v"],["lit",1]],
            ["lit",0],["op","+",["var","v"],["call","sum",[[null,["op","-",["var","v"],["lit",1]]]]]]]}}"""
        val goal = """["op","==",["call","sum",[[null,["var","x"]]]],
            ["op","index",["lit",[0,1,3,6]],["var","x"]]]"""
        val result = run(goal, functions = funcs)
        assertEquals("no_violation", result["status"].asString)
        assertEquals(4, result["metrics"].asJsonObject["completedModels"].asInt)
        assertEquals(4, result["metrics"].asJsonObject["maxCallDepth"].asInt)
        assertEquals("budget_exhausted", run(goal, functions = funcs, limits = """{"maxCallDepth":2}""")["status"].asString)
    }

    @Test
    fun comprehensionsWithSymbolicLengthRestoreEnvironments() {
        val goal = """["let",[["i",["lit",99]]],["op","&&",
            ["op","==",["for","i",["var","xs"],["var","i"]],["var","xs"]],
            ["op","==",["var","i"],["lit",99]]]]"""
        val result = run(goal, """{"xs":[[],[null],[2,3],[1,2,3]]}""")
        assertEquals("no_violation", result["status"].asString)
        assertTrue(result["metrics"].asJsonObject["forks"].asInt > 0)
    }

    @Test
    fun feasibilityAndBudgetsRemainDistinctFromSafety() {
        val unreachable = """["op","||",["lit",true],["unsupported","unreachable"]]"""
        assertEquals("no_violation", run(unreachable)["status"].asString)
        val partial = """["if",["op","==",["var","x"],["lit",1]],["lit",true],["unsupported","outside profile",{"line":5}]]"""
        val result = run(partial)
        assertEquals("unsupported", result["status"].asString)
        assertEquals(5, result["source"].asJsonObject["line"].asInt)
        assertEquals("budget_exhausted", run(unreachable, limits = """{"maxNodes":2}""")["status"].asString)
        assertEquals("budget_exhausted", run(unreachable, limits = """{"maxSteps":1}""")["status"].asString)
    }

    @Test
    fun defaultsUseDefinitionScopeAndAreEvaluatedWhenOverridden() {
        val funcs = """{"f":{"params":[["x",["lit",8]],["y",["var","x"]]],"body":["var","y"]}}"""
        val result = run("""["op","==",["call","f",[[null,["lit",17]]]],["var","x"]]""", functions = funcs)
        assertEquals("no_violation", result["status"].asString)
        val failing = """{"f":{"params":[["v",["assert",["lit",false],["lit",1],"default"]]],"body":["var","v"]}}"""
        assertEquals("default", run("""["call","f",[[null,["lit",7]]]]""", functions = failing)["source"].asString)
    }
    @Test
    fun solvesAProductWithMoreThanFourBillionModelsWithoutEnumeratingIt() {
        val inputs = (0 until 32).joinToString(prefix = "{", postfix = "}") { i -> """"x$i":[false,true]""" }
        val bad = run("""["op","&&",["lit",true],["op","==",["var","x0"],["var","x31"]]]""", inputs)
        assertEquals("candidate", bad["status"].asString)
        val model = bad["inputs"].asJsonObject
        assertEquals(32, model.size())
        assertTrue(model["x0"].asBoolean != model["x31"].asBoolean)
        assertTrue(bad["metrics"].asJsonObject["diagramNodes"].asInt < 100)
        val safe = run("""["op","==",["var","x15"],["var","x15"]]""", inputs)
        assertEquals("no_violation", safe["status"].asString)
        assertEquals("4294967296", safe["metrics"].asJsonObject["completedModels"].asString)
    }

    @Test
    fun rejectsMalformedIrBeforeExploringEitherBranch() {
        val malformed = listOf(
            """["if",["lit",true],["lit",true],["var"]]""",
            """["op","+",["lit",1],["lit",2],["lit",3]]""",
            """["op","ord"]""",
            """["op","ord",["lit","A"],["lit","B"]]""",
            """["lit",{"x":2}]""",
            """["let",[["x"]],["lit",true]]""",
            """["call","f",[[null]]]""",
        )
        malformed.forEach { assertFailsWith<IllegalArgumentException> { run(it) } }
        assertFailsWith<IllegalArgumentException> { run("""["lit",true]""", inputs = """{"x":[1e1000]}""") }
        val duplicates = """{"unused":{"params":[["a",null],["a",null]],"body":["lit",42]}}"""
        assertFailsWith<IllegalArgumentException> { run("""["lit",true]""", functions = duplicates) }
        assertFailsWith<IllegalArgumentException> { run("""["lit",true]""", functions = """{"missing":{"params":[]}}""") }
    }

}
