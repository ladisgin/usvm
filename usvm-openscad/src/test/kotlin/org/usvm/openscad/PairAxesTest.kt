package org.usvm.openscad

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PairAxesTest {
    private fun query(inputs: String, goal: String, options: String = "") =
        JsonParser.parseString("""{"inputs":$inputs,"goal":$goal,"pairAxes":true$options}""").asJsonObject

    @Test
    fun groupedPairsFitTheBudgetWithoutEnumeratingTheDomain() {
        val inputs = listOf("x", "y").flatMap { v -> (0..13).map { """"$v$it":[0,1]""" } }
            .joinToString(",", "{", "}")
        val sum = (0..13).map { """["op","abs",["op","-",["var","x$it"],["var","y$it"]]]""" }
            .reduce { a, b -> """["op","+",$a,$b]""" }
        val program = query(inputs, """["op","<=",$sum,["lit",14]]""", ""","limits":{"maxNodes":2000}""")
        val report = CorpusMachine.analyze(program)
        assertEquals("no_violation", report["status"].asString)
        assertEquals(268435456L, report["metrics"].asJsonObject["completedModels"].asLong)
        program.addProperty("pairAxes", false)
        assertEquals("budget_exhausted", CorpusMachine.analyze(program)["status"].asString)
        val failing = query(inputs, """["op","<=",$sum,["lit",13]]""")
        val witness = CorpusMachine.analyze(failing)["inputs"].asJsonObject
        assertEquals(failing["inputs"].asJsonObject.keySet().toList(), witness.keySet().toList())
        for (i in 0..13) {
            assertEquals(0, witness["x$i"].asInt)
            assertEquals(1, witness["y$i"].asInt)
        }
    }

    @Test
    fun earlierInputsWinEvenWhenLaterLevelsTestThem() {
        val inputs = """{"x":[0,1],"y":[0,1,1],"z":[0,1]}"""
        // Pairing x,z makes the diagram visit z before y. The failure y=0,z=1
        // must precede y=1,z=0, including when the predicate is an assertion.
        val goal = """["assert",["op","==",["op","+",["var","x"],["var","z"]],["var","y"]],["lit",true]]"""
        val program = query(inputs, goal)
        assertContentEquals(intArrayOf(0, 2, 1), validateMachineIr(program))
        val report = CorpusMachine.analyze(program)
        assertEquals("assertion", report["reason"].asString)
        assertEquals("""{"x":0,"y":0,"z":1}""", report["inputs"].toString())
        program.addProperty("pairAxes", false)
        assertEquals(CorpusMachine.analyze(program)["inputs"], report["inputs"])
    }

    @Test
    fun reorderedAxesCanShareBindingsMergeLiteralsAndVisitTheSmallerBranch() {
        val program = query("""{"x":[0,1],"y":[1,0,0],"z":[0,1]}""",
            """["let",[["d",["op","-",["var","x"],["var","z"]]],
                       ["n",["if",["var","z"],["lit",5],["lit",2]]]],
                ["if",["var","y"],["op","==",["var","n"],["lit",2]],["lit",false]]]""",
            ""","mergeLiteralIf":true,"smallBranchFirst":true,"shareBindings":true""")
        assertContentEquals(intArrayOf(0, 2, 1), validateMachineIr(program))
        val report = CorpusMachine.analyze(program)
        assertEquals("""{"x":0,"y":1,"z":1}""", report["inputs"].toString())
        assertEquals(1, report.getAsJsonObject("metrics")["forks"].asInt)
    }

    @Test
    fun duplicateIndicesAndSkippedAxesAgreeWithAnExhaustiveOracle() {
        val choices = listOf(listOf(0, 0, 1), listOf(1, 0), listOf(1, 1, 0), listOf(0, 1))
        val diagrams = DecisionDiagrams(choices.map { it.size }, 4096, intArrayOf(2, 0, 3, 1))
        val args = choices.mapIndexed { i, values -> diagrams.variable(i, values) }
        for (mask in 0..255) {
            fun matches(a: Int, b: Int, c: Int) = mask and (1 shl (4 * a + 2 * b + c)) != 0
            val path = diagrams.lift(diagrams.constant(true), args) {
                matches(it[0] as Int, it[1] as Int, it[2] as Int)
            }
            val expected = buildList {
                for ((i, a) in choices[0].withIndex()) for ((j, b) in choices[1].withIndex()) {
                    for ((k, c) in choices[2].withIndex()) if (matches(a, b, c)) add(intArrayOf(i, j, k, 0))
                }
            }
            val witness = diagrams.witness(path)
            assertContentEquals(expected.firstOrNull(), witness)
            if (witness != null) assertEquals(true, diagrams.evaluate(path, witness))
            assertEquals(expected.size * 2, diagrams.cardinality(path).toInt())
        }
    }

    @Test
    fun echoKeepsBothDuplicateChoiceIndicesInOriginalOrder() {
        val program = query("""{"x":[0,1],"y":[0,0],"z":[0,1]}""",
            """["echo",{},[[null,["op","+",["var","x"],["var","z"]]]],["lit",true]]""",
            ""","observeEcho":true""")
        assertNull(validateMachineIr(program))
        val events = CorpusMachine.analyze(program)["echoEvents"].asJsonArray
        assertEquals(8, events.size())
        assertEquals("[0,1,0]", events[2].asJsonObject["choices"].toString())
        program.addProperty("pairAxes", false)
        assertEquals(events, CorpusMachine.analyze(program)["echoEvents"])
    }

    @Test
    fun rejectsInvalidModesAndBoundsWitnessWork() {
        val program = query("""{"x":[0]}""", """["lit",true]""", ""","continuousInputs":{"x":[0,1]}""")
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program) }
        program.remove("continuousInputs")
        program.addProperty("pairAxes", 1)
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program) }

        val dd = DecisionDiagrams(List(3) { 2 }, 12, intArrayOf(0, 2, 1))
        val path = (0..2).map { dd.variable(it, listOf(false, true)) }.reduce(dd::and)
        assertFailsWith<DiagramBudgetExceeded> { dd.witness(path) }
    }
}
