package org.usvm.openscad

import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EarlyIdealSolverTest {
    private val config = JsonObject().apply { addProperty("solver", "z3") }
    private val tree = IdealSolverTree(emptyList(), IdealSpatialContract("disjoint_box", null))
    private val span = RealInterval(1.0, 2.0)

    private fun observed(relation: String = "undetermined") = IdealExecution(JsonObject().apply {
        addProperty("status", "ideal_observed")
        add("idealCsg", JsonObject().apply { addProperty("relation", relation) })
    }, tree, null)

    private fun split(cut: Double) = IdealExecution(JsonObject().apply {
        addProperty("status", "refine")
    }, null, IntervalSplitHint("x", cut))

    private fun answer(status: String) = JsonObject().apply {
        addProperty("status", status)
        addProperty("checks", if (status == "unsupported") 0 else 1)
    }

    @Test
    fun localQueriesShareOneBudgetAndDoNotRepeatOnRefinements() {
        val budgets = mutableListOf<IdealSolverBudget>()
        val search = EarlyIdealSolver(config, "x", { true }, { observed() }) { _, _, budget ->
            budgets.add(budget)
            answer("unsat")
        }
        search.observe(span, split(1.5), 1)
        search.observe(RealInterval(1.0, 1.25), observed(), 2)
        assertEquals(2, budgets.size)
        assertSame(budgets.first(), budgets.last())
        val report = search.report()
        assertEquals("unknown", report["status"].asString)
        assertFalse(report.has("witness"))
        val regions = report.getAsJsonArray("regions")
        assertEquals(1.5, regions[0].asJsonObject.getAsJsonArray("domain")[1].asDouble)
        assertEquals(Math.nextUp(1.5), regions[1].asJsonObject.getAsJsonArray("domain")[0].asDouble)
    }

    @Test
    fun skipResolvedBoxesAndRespectTheMachineStepLimit() {
        var steps = true
        val search = EarlyIdealSolver(config, "x", { steps }, { steps = false; observed() }) { _, _, _ ->
            error("Must not query a solved or budget-limited box")
        }
        search.observe(span, observed("satisfied"), 1)
        search.observe(span, observed("violated"), 2)
        assertTrue(steps)
        search.observe(span, split(1.5), 3)
        assertFalse(steps)
        assertEquals(0, search.report()["checks"].asInt)
    }

    @Test
    fun splitAtZeroKeepsBothSignsOnTheSameSide() {
        val regions = mutableListOf<RealInterval>()
        val search = EarlyIdealSolver(config, "x", { true }, { regions.add(it); observed("satisfied") }) { _, _, _ ->
            error("Unexpected query")
        }
        search.observe(RealInterval(-1.0, 1.0), split(-Double.MIN_VALUE), 1)
        assertEquals(RealInterval(-1.0, -Double.MIN_VALUE), regions[0])
        assertEquals(RealInterval(-0.0, 1.0), regions[1])
    }

    @Test
    fun auxiliaryTraversalCannotExpandWithoutBound() {
        var records = 0
        val search = EarlyIdealSolver(config, "x", { true }, { slice ->
            records++
            split((slice.lower + slice.upper) / 2)
        }) { _, _, _ -> error("No single tree") }
        search.observe(span, split(1.5), 1)
        assertEquals(32, records)
        assertTrue(search.report()["reason"].asString.contains("budget"))
    }
}
