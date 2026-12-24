package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval

/** Optional wall clock from entry to interval analysis. Mark a query only after
 * encoding succeeds and a solver check is about to run. */
internal class IdealSolverTiming(private val start: Long, private val boxes: () -> Int) {
    private val fields = JsonObject()

    private fun elapsed() = (System.nanoTime() - start) / 1_000_000.0

    fun beforeCheck() {
        if (fields.has("firstQueryMillis")) return
        fields.addProperty("firstQueryMillis", elapsed())
        fields.addProperty("boxesAtFirstQuery", boxes())
    }

    fun witness(steps: Int) {
        if (fields.has("witnessMillis")) return
        fields.addProperty("witnessMillis", elapsed())
        fields.addProperty("boxesAtWitness", boxes())
        fields.addProperty("stepsAtWitness", steps)
    }

    fun attach(answer: JsonObject) {
        for ((key, value) in fields.entrySet()) answer.add(key, value)
    }
}

/** Only an ideal_observed execution supplies a tree valid on the entire span.
 * A guard cut is a hint for a fresh execution, never permission to extend a tree. */
internal data class IdealExecution(
    val report: JsonObject,
    val tree: IdealSolverTree?,
    val guardCut: IntervalSplitHint?,
) {
    fun unresolvedTree(): IdealSolverTree? =
        tree?.takeIf { report.getAsJsonObject("idealCsg")?.get("relation")?.asString == "undetermined" }
}

/**
 * An opportunistic search alongside interval coverage. Its result is never fed
 * back as an interval observation. Keep the first confirmed point and continue
 * the original coverage walk with whatever machine steps remain.
 */
internal class EarlyIdealSolver(
    private val solver: JsonObject,
    private val name: String,
    private val hasSteps: () -> Boolean,
    private val record: (RealInterval) -> IdealExecution,
    private val query: (RealInterval, IdealSolverTree, IdealSolverBudget) -> JsonObject,
) {
    private val budget by lazy { IdealSolverBudget() }
    private val regions = JsonArray()
    private val queried = mutableListOf<RealInterval>()
    private val explored = mutableSetOf<RealInterval>()
    private var records = 0
    private var checks = 0
    private var witness: JsonObject? = null
    private var stopped = false

    private fun available() = hasSteps() && budget.remaining().isPositive() && regions.size() < 16

    private fun covered(span: RealInterval) = queried.any { it.lower <= span.lower && span.upper <= it.upper }

    private fun reread(span: RealInterval): IdealExecution? {
        // Count auxiliary executions independently of the number of solver calls.
        // A long sequence of guards can require many reads before any tree exists.
        if (records >= 32 || !available()) {
            stopped = true
            return null
        }
        records++
        val execution = record(span)
        val status = execution.report["status"].asString
        if (status == "budget_exhausted" || !available()) {
            stopped = true
            return null
        }
        if (status != "refine") explored.add(span)
        return execution
    }

    fun observe(span: RealInterval, execution: IdealExecution, boxIndex: Int) {
        if (witness != null || stopped || covered(span)) return
        visit(span, execution, boxIndex, tracked = false)
    }

    private fun visit(span: RealInterval, execution: IdealExecution, boxIndex: Int, tracked: Boolean) {
        val status = execution.report["status"].asString
        if (status == "refine") {
            val hint = execution.guardCut ?: return
            val cut = hint.leftUpper
            if (hint.input != name || !cut.isFinite() || cut < span.lower || cut >= span.upper ||
                !explored.add(span)) return
            // The two guards are exact for binary64, including < versus <=.
            // Never use the closed probeBounds of a strict order as a guard.
            val left = RealInterval(span.lower, if (cut == 0.0) 0.0 else cut)
            val next = Math.nextUp(cut)
            val right = RealInterval(if (next == 0.0) -0.0 else next, span.upper)
            for (child in listOf(left, right)) {
                if (witness != null || stopped) break
                if (covered(child) || child in explored) continue
                visit(child, reread(child) ?: break, boxIndex, tracked = true)
            }
            return
        }
        val tree = execution.unresolvedTree() ?: return
        if (!available()) {
            stopped = true
            return
        }
        var answer = query(span, tree, budget)
        // Only the auxiliary pass tracks wave provenance. Enabling it inside
        // ordinary coverage would change the identity of diagram leaves.
        if (!tracked && tree.missingExpression && answer["status"].asString == "unsupported" && explored.add(span)) {
            val selected = reread(span)?.unresolvedTree()
            if (stopped) {
                answer.addProperty("status", "unknown")
                answer.addProperty("reason", "Budget exhausted while recording the CSG expression")
            } else if (selected != null) {
                answer = query(span, selected, budget)
            }
        }
        if (!hasSteps() || !budget.remaining().isPositive()) stopped = true
        val count = answer["checks"]?.asInt ?: 0
        if (count > 0) queried.add(span)
        checks += count
        answer.add("domain", JsonArray().apply { add(span.lower); add(span.upper) })
        answer.addProperty("boxIndex", boxIndex)
        regions.add(answer)
        if (answer.has("witness")) witness = answer
    }

    fun report() = JsonObject().apply {
        add("solver", solver["solver"])
        solver["precision"]?.let { add("precision", it) }
        addProperty("parameter", name)
        addProperty("timing", "early")
        addProperty("checks", checks)
        add("regions", regions)
        val found = witness
        if (found != null) {
            for (key in listOf("status", "reason", "witness", "observation", "point")) add(key, found[key])
        } else {
            // A real UNSAT on a single path cannot certify binary64 coverage.
            addProperty("status", "unknown")
            addProperty("reason", when {
                stopped -> "Early path query budget exhausted"
                regions.isEmpty -> "No unresolved single-path CSG box was available"
                else -> "No violation confirmed during interval coverage"
            })
        }
    }
}
