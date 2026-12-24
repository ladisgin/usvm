package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.ksmt.KContext
import io.ksmt.solver.dreal.KDRealResult
import io.ksmt.solver.dreal.KDRealSolver
import io.ksmt.solver.z3.KZ3Solver
import org.usvm.approximation.RealInterval
import kotlin.time.Duration.Companion.seconds

internal class IdealSolverTree(val roots: List<BoundsNode>, val contract: IdealSpatialContract) {
    var missingExpression = false
        private set

    fun markMissingExpression() {
        missingExpression = true
    }
}

internal fun checkIdealSolver(
    tree: IdealSolverTree?, name: String, domain: RealInterval, precision: Double,
    pathBudget: IdealSolverBudget?, exhausted: Boolean, timing: IdealSolverTiming?, evaluate: (Double) -> JsonObject?,
): JsonObject {
    val result = JsonObject().apply {
        addProperty("solver", "dreal")
        addProperty("precision", precision)
        addProperty("parameter", name)
        addProperty("checks", 0)
    }
    fun answer(status: String, reason: String) = result.apply {
        addProperty("status", status)
        addProperty("reason", reason)
    }
    if (exhausted) return answer("unknown", "Budget exhausted while recording CSG expressions")
    if (tree == null) return answer("unsupported", "No single CSG tree for the input domain")
    val executable = System.getenv("USVM_DREAL") ?: "dreal"
    if (executable.isBlank()) return answer("unknown", "Missing dReal executable")
    val interval = KContext(simplificationMode = KContext.SimplificationMode.NO_SIMPLIFY).use { ctx ->
        val variable = ctx.mkConst("parameter", ctx.realSort)
        val violation = idealSmtViolation(ctx, variable, name, domain, tree.roots, tree.contract,
            allowConstant = pathBudget != null, onMissingExpression = tree::markMissingExpression)
            ?: return answer("unsupported", "Unsupported placement, size or CSG operation")
        KDRealSolver(ctx, executable, ::KZ3Solver).use { solver ->
            solver.configure { this.precision = precision }
            solver.assert(ctx.mkArithLe(ctx.idealSmtNumber(domain.lower), variable))
            solver.assert(ctx.mkArithLe(variable, ctx.idealSmtNumber(domain.upper)))
            solver.assert(violation)
            val remaining = pathBudget?.remaining() ?: 5.seconds
            if (!remaining.isPositive()) return answer("unknown", "Solver budget exhausted")
            result.addProperty("checks", 1)
            timing?.beforeCheck()
            when (val response = solver.checkInterval(remaining)) {
                KDRealResult.Unsat -> return answer("unsat", "Real violation excluded by dReal and Z3")
                KDRealResult.UnverifiedUnsat -> return answer("unknown", "Unverified dReal unsat")
                is KDRealResult.Unknown -> return answer("unknown", response.reason)
                is KDRealResult.DeltaSat -> response.intervals.getValue(variable.decl)
            }
        }
    }
    result.add("interval", JsonArray().apply { add(interval.lower); add(interval.upper) })
    val lo = maxOf(domain.lower, interval.lower)
    val hi = minOf(domain.upper, interval.upper)
    if (lo > hi) return answer("delta-sat", "No candidate in the input domain")
    val point = if (lo == hi) {
        if (domain.lower == domain.upper) domain.lower else lo
    } else (lo * 0.5 + hi * 0.5).coerceIn(lo, hi)
    if (pathBudget != null && !pathBudget.remaining().isPositive())
        return answer("unknown", "Solver budget exhausted before point replay")
    return confirmIdealPoint(result, "delta-sat", name, point, evaluate)
}

internal fun confirmIdealPoint(
    result: JsonObject, status: String, name: String, point: Double, evaluate: (Double) -> JsonObject?,
): JsonObject {
    fun answer(reason: String) = result.apply {
        addProperty("status", status)
        addProperty("reason", reason)
    }
    val checked = evaluate(point) ?: return answer("No steps left to check a point")
    result.addProperty("point", point)
    if (checked["status"].asString == "budget_exhausted") {
        return answer("Budget exhausted while checking the point on the original program")
    }
    if (checked["status"].asString != "ideal_observed" ||
        checked.getAsJsonObject("idealCsg")?.get("relation")?.asString != "violated") {
        return answer("The original program did not confirm the violation")
    }
    result.add("witness", JsonObject().apply { addProperty(name, point) })
    result.add("observation", checked["idealCsg"])
    return answer("Violation confirmed on the original ideal CSG program")
}
