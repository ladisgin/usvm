package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdealRectangleCoverageTest {
    private fun refine(input: String? = null, cut: Double = 0.0) = JsonObject().apply {
        addProperty("status", "refine")
        addProperty("reason", "split")
        if (input != null) add("intervalSplit", JsonObject().apply {
            addProperty("input", input)
            addProperty("leftUpper", cut)
        })
    }

    private fun prove() = JsonObject().apply {
        addProperty("status", "ideal_observed")
        add("idealCsg", JsonObject().apply { addProperty("relation", "satisfied") })
    }

    @Test
    fun everyBudgetKeepsAPartitionOnTheNinePointLattice() {
        val x = listOf(-Double.MIN_VALUE, 0.0, Double.MIN_VALUE)
        val y = listOf(Math.nextDown(1.0), 1.0, Math.nextUp(1.0))
        val domain = mapOf("y" to RealInterval(y.first(), y.last()), "x" to RealInterval(x.first(), x.last()))
        for (budget in 1..17) {
            val report = coverIdealDomain(domain, budget, { true }, true, null) { box ->
                if (box.values.all { it.lower == it.upper }) prove() else refine()
            }
            val coverage = report.getAsJsonObject("idealCoverage")
            val complete = budget == 17
            assertEquals(complete, coverage["complete"].asBoolean)
            assertEquals(if (complete) "ideal_satisfied" else "budget_exhausted", report["status"].asString)
            val boxes = coverage.getAsJsonArray("leaves").map { it.asJsonObject.getAsJsonObject("inputs") } +
                coverage.getAsJsonArray("unresolved").map { it.asJsonObject }
            fun JsonObject.contains(axis: String, value: Double): Boolean {
                val span = getAsJsonArray(axis)
                return span[0].asDouble <= value && value <= span[1].asDouble
            }
            for (a in x) for (b in y)
                assertEquals(1, boxes.count { it.contains("x", a) && it.contains("y", b) }, "$budget $a $b")
            for (box in boxes) {
                assertEquals(domain.keys, box.keySet())
                if (box.contains("x", 0.0)) {
                    val span = box.getAsJsonArray("x")
                    if (span[0].asDouble == 0.0) assertEquals(-0.0, span[0].asDouble)
                    if (span[1].asDouble == 0.0) assertEquals(0.0, span[1].asDouble)
                }
            }
        }
    }

    @Test
    fun axisSelectionIsRelativeAndSurvivesOverflowAndBadHints() {
        val large = RealInterval(-Double.MAX_VALUE, Double.MAX_VALUE)
        val small = RealInterval(0.0, Double.MIN_VALUE)
        val domain = mapOf("z" to small, "a" to large)
        for (hint in listOf("z" to small.upper, "other" to 0.0, "a" to large.upper)) {
            val visited = mutableListOf<Map<String, RealInterval>>()
            val result = coverIdealDomain(domain, 3, { true }, true, null) { box ->
                visited.add(box)
                refine(hint.first, hint.second)
            }
            assertEquals(large.lower, visited[1].getValue("a").lower)
            assertEquals(0.0, visited[1].getValue("a").upper)
            assertEquals(small, visited[1]["z"])
            assertEquals(visited[1]["a"], visited[2]["a"])
            assertEquals(0.0, visited[2].getValue("z").upper)
            assertEquals(4, result.getAsJsonObject("idealCoverage").getAsJsonArray("unresolved").size())
        }
    }

    @Test
    fun aHintOnAResolvedAxisCannotPreventTheOtherSplit() {
        // The true width exceeds 1 even though the subtraction rounds to 1.
        val wide = RealInterval(-Math.scalb(1.0, -53), 1.0)
        val narrow = RealInterval(0.0, 1.0)
        val domain = mapOf("x" to narrow, "y" to wide)
        val result = coverIdealDomain(domain, 3, { true }, true, 1.0) { box ->
            assertEquals(narrow, box["x"])
            refine("x", .1)
        }
        assertEquals("inconclusive", result["status"].asString)
        val cover = result.getAsJsonObject("idealCoverage")
        assertFalse(cover["complete"].asBoolean)
        assertEquals(2, cover.getAsJsonArray("unresolved").size())
        assertTrue(cover.getAsJsonArray("leaves").isEmpty)
    }

    @Test
    fun rawIrValidatesBothAxesAndRetainsOneAxisForSolverAndZ() {
        val program = JsonParser.parseString("""
            {"inputs":{"x":[0],"y":[0],"z":[0]},"continuousInputs":{"x":[1,2],"y":[2,3]},
             "idealCsgContract":{"kind":"contains_box","min":[0,0,0],"max":[1,1,1]},"goal":["lit",[]]}
        """).asJsonObject
        validateMachineIr(program)
        for (solver in listOf("""{"solver":"mathsat"}""", """{"solver":"dreal","precision":0.001}""")) {
            program.add("idealSolver", JsonParser.parseString(solver))
            assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
            program.remove("idealSolver")
        }
        val domain = program.getAsJsonObject("continuousInputs")
        domain.add("z", JsonParser.parseString("[1,2]"))
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
        domain.remove("z")
        domain.add("y", JsonParser.parseString("[3,2]"))
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program) }
        domain.add("y", JsonParser.parseString("[2,3]"))
        program.remove("idealCsgContract")
        program.add("idealZContract", JsonParser.parseString("""
            {"kind":"bounds","min":[null,null,null],"max":[null,null,2]}
        """))
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
    }
}
