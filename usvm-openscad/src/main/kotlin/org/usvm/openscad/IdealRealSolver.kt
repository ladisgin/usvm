package org.usvm.openscad

import com.google.gson.JsonObject
import io.ksmt.KContext
import io.ksmt.expr.KRealNumExpr
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.real.KCvc5RealSolver
import io.ksmt.solver.real.KRealSmtSolver
import io.ksmt.solver.real.KZ3RealSolver
import io.ksmt.utils.ArithUtils.bigIntegerValue
import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import java.math.MathContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal fun openRealSolver(ctx: KContext, name: String, executable: String): KRealSmtSolver = when (name) {
    "cvc5" -> KCvc5RealSolver(ctx, executable)
    "z3" -> KZ3RealSolver(ctx, executable)
    else -> error("Unknown real solver $name")
}

// KSMT can forward an IOException with local executable and temporary file paths.
internal fun KRealSmtSolver.safeReason(name: String): String = when (val reason = reasonOfUnknown()) {
    "Solver timeout", "Solver interrupted", "Solver returned unknown",
    "Solver failed or produced invalid output", "Unexpected solver response",
    "Transcendental SAT requires independent validation", "Cannot access solver" -> reason
    else -> "Cannot run $name query"
}

// Compare exact rationals before rounding. A model outside the input domain
// could otherwise round to one of the endpoints and pass a double-only check.
private fun KRealNumExpr.idealCandidate(domain: RealInterval, radians: Boolean = false): Double? {
    val n = BigDecimal(numerator.bigIntegerValue)
    val d = BigDecimal(denominator.bigIntegerValue)
    if (d.signum() <= 0) return null
    val lo = BigDecimal(domain.lower) * d
    val hi = BigDecimal(domain.upper) * d
    if (radians) {
        // Require lo * pi <= 180 * n <= hi * pi for both enclosing
        // values of pi. This also covers negative and zero endpoints.
        val scaled = n * BigDecimal(180)
        for (pi in listOf(BigDecimal(Math.nextDown(Math.PI)), BigDecimal(Math.nextUp(Math.PI)))) {
            if (scaled < lo * pi || scaled > hi * pi) return null
        }
    } else if (n < lo || n > hi) return null
    if (domain.lower == domain.upper) return domain.lower
    val value = n.divide(d, MathContext.DECIMAL128).toDouble()
    val point = if (radians) Math.toDegrees(value) else value
    return point.takeIf { it in domain.lower..domain.upper }
}

// If the input occurs only as sin(a) and cos(a), r = a * pi / 180
// eliminates the product of the unknown and pi from the wave arguments.
// Keep the original status and convert any rational r only for replay.
private fun KContext.radianCandidate(
    solverName: String, executable: String, tree: IdealSolverTree, name: String, domain: RealInterval,
    report: JsonObject, remaining: () -> Duration, count: () -> Unit,
): Double? = openRealSolver(this, solverName, executable).use { solver ->
    val r = mkConst("radians", realSort)
    val violation = idealSmtViolation(this, r, name, domain, tree.roots, tree.contract, wavesOnly = true) { sine, angle ->
        // NO_SIMPLIFY keeps every step of a transformed angle distinct from r.
        when {
            angle !== r -> null
            sine -> solver.trig.sin(r)
            else -> solver.trig.cos(r)
        }
    } ?: return null
    solver.assert(solver.trig.radians(idealSmtNumber(domain.lower)) le r)
    solver.assert(r le solver.trig.radians(idealSmtNumber(domain.upper)))
    solver.assert(violation)
    if (!remaining().isPositive()) return null
    count()
    val status = solver.check(minOf(remaining(), 600.milliseconds))
    report.addProperty("radianStatus", status.name.lowercase())
    report.addProperty("rawRadianStatus", solver.rawStatus?.name?.lowercase())
    if (status == KSolverStatus.UNKNOWN) report.addProperty("radianReason", solver.safeReason(solverName))
    if (solver.rawStatus != KSolverStatus.SAT || !remaining().isPositive()) return null
    count()
    val model = solver.getRationalValue(r, minOf(remaining(), 600.milliseconds)) ?: return null
    val point = model.idealCandidate(domain, radians = true) ?: return null
    report.addProperty("candidateSource", "radian_model")
    return point
}

internal fun checkIdealRealSolver(
    solverName: String, tree: IdealSolverTree?, name: String, domain: RealInterval, exhausted: Boolean,
    pathBudget: IdealSolverBudget?, timing: IdealSolverTiming?, evaluate: (Double) -> JsonObject?,
): JsonObject {
    val report = JsonObject().apply {
        addProperty("solver", solverName)
        addProperty("parameter", name)
        addProperty("checks", 0)
    }
    fun answer(status: String, reason: String) = report.apply {
        addProperty("status", status)
        addProperty("reason", reason)
    }
    if (exhausted) return answer("unknown", "Budget exhausted while recording trigonometric expressions")
    if (tree == null) return answer("unsupported", "No single CSG tree for the input domain")
    val executable = System.getenv("USVM_${solverName.uppercase()}") ?: solverName
    if (executable.isBlank()) return answer("unknown", "Missing $solverName executable")
    val budget = pathBudget ?: IdealSolverBudget()
    fun remaining() = budget.remaining()
    var checks = 0
    fun count() = report.addProperty("checks", ++checks)

    val candidate = KContext(simplificationMode = KContext.SimplificationMode.NO_SIMPLIFY).use { ctx ->
        openRealSolver(ctx, solverName, executable).use solving@{ solver ->
            val x = ctx.mkConst("parameter", ctx.realSort)
            val violation = idealSmtViolation(ctx, x, name, domain, tree.roots, tree.contract,
                allowConstant = pathBudget != null, onMissingExpression = tree::markMissingExpression) { sine, degrees ->
                if (sine) solver.trig.sinDegrees(degrees) else solver.trig.cosDegrees(degrees)
            } ?: return answer("unsupported", "Unsupported placement, size or CSG operation")
            solver.assert(ctx.mkArithLe(ctx.idealSmtNumber(domain.lower), x))
            solver.assert(ctx.mkArithLe(x, ctx.idealSmtNumber(domain.upper)))
            solver.assert(violation)
            if (!remaining().isPositive()) return answer("unknown", "Solver budget exhausted")
            count()
            timing?.beforeCheck()
            val full = solver.check(minOf(remaining(), 2.seconds))
            val raw = solver.rawStatus
            val status = full.name.lowercase()
            report.addProperty("domainStatus", status)
            report.addProperty("rawDomainStatus", raw?.name?.lowercase())
            if (full == KSolverStatus.UNSAT) return answer(status, "$solverName excluded the real violation")
            if (full == KSolverStatus.UNKNOWN) {
                val reason = solver.safeReason(solverName)
                report.addProperty("domainReason", reason)
                if (raw != KSolverStatus.SAT && reason != "Solver timeout" && reason != "Solver returned unknown") {
                    return answer(status, reason)
                }
            }
            if (raw == KSolverStatus.SAT && remaining().isPositive()) {
                count()
                val model = solver.getRationalValue(x, minOf(remaining(), 1.seconds))
                if (model != null) {
                    val point = model.idealCandidate(domain) ?: return answer(status, "Model outside the input domain")
                    report.addProperty("candidateSource", "model")
                    return@solving point
                }
            }

            if (raw == KSolverStatus.UNKNOWN && remaining().isPositive()) {
                ctx.radianCandidate(solverName, executable, tree, name, domain, report, ::remaining, ::count)
                    ?.let { return@solving it }
            }

            // An unknown domain query or a symbolic model can still admit an
            // exact equality query. Keep its answer separate from the domain.
            val middle = (domain.lower * .5 + domain.upper * .5).coerceIn(domain.lower, domain.upper)
            for (point in linkedSetOf(middle, domain.lower, domain.upper)) {
                if (!remaining().isPositive()) break
                count()
                val fixed = ctx.mkEq(x, ctx.idealSmtNumber(point))
                val checked = solver.checkWithAssumptions(listOf(fixed), minOf(remaining(), 500.milliseconds))
                report.addProperty("pointStatus", checked.name.lowercase())
                report.addProperty("rawPointStatus", solver.rawStatus?.name?.lowercase())
                if (solver.rawStatus == KSolverStatus.SAT) {
                    report.addProperty("candidateSource", "equality")
                    return@solving point
                }
            }
            return answer(status, "No input obtained for replay")
        }
    }
    if (pathBudget != null && !pathBudget.remaining().isPositive())
        return answer("unknown", "Solver budget exhausted before point replay")
    return confirmIdealPoint(report, report["domainStatus"].asString, name, candidate, evaluate)
}
