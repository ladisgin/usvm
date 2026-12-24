package org.usvm.openscad

import com.google.gson.JsonObject
import io.ksmt.KContext
import io.ksmt.expr.KExpr
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.mathsat.KMathSatSolver
import io.ksmt.sort.KBoolSort
import org.usvm.approximation.RealInterval
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

internal fun checkIdealMathSat(
    tree: IdealSolverTree?, name: String, domain: RealInterval, exhausted: Boolean,
    evaluate: (Double) -> JsonObject?,
): JsonObject {
    val report = JsonObject().apply {
        addProperty("solver", "mathsat")
        addProperty("parameter", name)
        addProperty("checks", 0)
    }
    fun answer(status: String, reason: String) = report.apply {
        addProperty("status", status)
        addProperty("reason", reason)
    }
    if (exhausted) return answer("unknown", "Budget exhausted while recording trigonometric expressions")
    if (tree == null) return answer("unsupported", "No single CSG tree for the input domain")
    val executable = System.getenv("USVM_MATHSAT") ?: "mathsat"
    if (executable.isBlank()) return answer("unknown", "Missing MathSAT executable")
    val start = System.nanoTime()
    fun budget() = 5.seconds - (System.nanoTime() - start).nanoseconds
    val candidate = KContext(simplificationMode = KContext.SimplificationMode.NO_SIMPLIFY).use { ctx ->
        KMathSatSolver(ctx, executable).use solving@{ solver ->
            val x = ctx.mkConst("parameter", ctx.realSort)
            val violation = idealSmtViolation(ctx, x, name, domain, tree.roots, tree.contract, solver.trig)
                ?: return answer("unsupported", "Unsupported placement, size or CSG operation")
            fun bounds(lo: Double, hi: Double) = listOf(
                ctx.mkArithLe(ctx.idealSmtNumber(lo), x), ctx.mkArithLe(x, ctx.idealSmtNumber(hi)),
            )
            solver.assert(bounds(domain.lower, domain.upper))
            solver.assert(violation)
            var checks = 0
            fun ask(extra: List<KExpr<KBoolSort>>): KSolverStatus {
                val remaining = budget()
                if (remaining <= 0.milliseconds && checks != 0) return KSolverStatus.UNKNOWN
                report.addProperty("checks", ++checks)
                val limit = if (extra.isEmpty()) 2.seconds else 400.milliseconds
                return solver.checkWithAssumptions(extra, minOf(remaining, limit))
            }
            val full = ask(emptyList())
            report.addProperty("domainStatus", full.name.lowercase())
            when (full) {
                KSolverStatus.UNSAT -> return answer("unsat", "MathSAT excluded the real violation")
                KSolverStatus.UNKNOWN -> {
                    val reason = solver.reasonOfUnknown()
                    report.addProperty("domainReason", reason)
                    if (reason != "MathSAT timeout") return answer("unknown", reason)
                }
                KSolverStatus.SAT -> Unit
            }

            // MathSAT 5.6.20 does not export transcendental models. Narrow the
            // domain using satisfiable subqueries. A timeout on the broad query
            // permits one independent equality query, never a negative conclusion.
            var lo = domain.lower
            var hi = domain.upper
            fun canAsk() = checks < 24 && budget() > 0.milliseconds
            fun exact(point: Double): Boolean {
                val status = ask(listOf(ctx.mkEq(x, ctx.idealSmtNumber(point))))
                report.addProperty("pointStatus", status.name.lowercase())
                return status == KSolverStatus.SAT
            }
            var firstSplit = true
            while (canAsk()) {
                val point = if (lo == hi) lo else (lo * .5 + hi * .5).coerceIn(lo, hi)
                if (exact(point)) return@solving point
                if (full != KSolverStatus.SAT || lo >= hi) break
                // A violation can consist solely of a shared boundary. Repeated
                // bisection of real intervals need never reach that boundary.
                if (firstSplit) {
                    if (lo != point && canAsk() && exact(lo)) return@solving lo
                    if (hi != point && canAsk() && exact(hi)) return@solving hi
                    firstSplit = false
                }
                if (point <= lo || point >= hi || !canAsk()) break
                if (ask(bounds(lo, point)) == KSolverStatus.SAT) {
                    hi = point
                } else if (canAsk() && ask(bounds(point, hi)) == KSolverStatus.SAT) {
                    lo = point
                } else break
            }
            if (full == KSolverStatus.UNKNOWN) return answer("unknown", "MathSAT timeout")
            return answer("sat", "Real violation possible, no exact input obtained")
        }
    }
    return confirmIdealPoint(report, "sat", name, candidate, evaluate)
}
