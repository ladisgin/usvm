package org.usvm.openscad

import io.ksmt.KContext
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.real.KRealSmtSolver
import org.usvm.approximation.AngleUnit
import org.usvm.approximation.TheoryAnswer
import org.usvm.approximation.TrigRangeOracle
import org.usvm.approximation.TrigRangeQuery
import org.usvm.approximation.TrigonometricFunction
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class RealTrigOracle(
    private val name: String,
    private val executable: String = System.getenv("USVM_${name.uppercase()}") ?: name,
    private val timeout: Duration = 5.seconds,
    private val onUnknown: (String) -> Unit = {},
) : TrigRangeOracle {
    private fun unknown(reason: String): TheoryAnswer {
        onUnknown(reason)
        return TheoryAnswer.UNKNOWN
    }

    override fun check(query: TrigRangeQuery): TheoryAnswer {
        if (executable.isBlank() || '\u0000' in executable) return unknown("Missing $name executable")
        if (query.function == TrigonometricFunction.TAN) {
            try {
                if (query.unit == AngleUnit.DEGREES) query.argument.tanDegrees() else query.argument.tanRadians()
            } catch (_: ArithmeticException) {
                return unknown("Tangent domain may contain a pole")
            }
        }
        return KContext(simplificationMode = KContext.SimplificationMode.NO_SIMPLIFY).use { ctx ->
            openRealSolver(ctx, name, executable).use { solver ->
                ctx.assertRangeViolation(solver, query)
                // Respect the backend's trust policy for transcendental SAT results.
                when (solver.check(timeout)) {
                    KSolverStatus.UNSAT -> TheoryAnswer.UNSAT
                    KSolverStatus.SAT -> TheoryAnswer.SAT
                    KSolverStatus.UNKNOWN -> unknown(solver.safeReason(name))
                }
            }
        }
    }
}

internal fun KContext.assertRangeViolation(solver: KRealSmtSolver, query: TrigRangeQuery) {
    // Convert the constant endpoints by the same positive factor, keeping the argument in radians.
    val angle = mkConst("radians", realSort)
    fun endpoint(value: Double) = idealSmtNumber(value).let {
        if (query.unit == AngleUnit.DEGREES) solver.trig.radians(it) else it
    }
    solver.assert(endpoint(query.argument.lower) le angle)
    solver.assert(angle le endpoint(query.argument.upper))
    val lower = idealSmtNumber(query.enclosure.lower)
    val upper = idealSmtNumber(query.enclosure.upper)
    val sine = solver.trig.sin(angle)
    val cosine = solver.trig.cos(angle)
    val violation = when (query.function) {
        TrigonometricFunction.SIN -> (sine lt lower) or (sine gt upper)
        TrigonometricFunction.COS -> (cosine lt lower) or (cosine gt upper)
        TrigonometricFunction.TAN -> {
            // Multiplication by a negative cosine reverses both inequalities.
            // Include poles as violations to keep the query free of symbolic division.
            val zero = mkRealNum(0)
            val below = lower * cosine
            val above = upper * cosine
            (cosine eq zero) or
                ((cosine gt zero) and ((sine lt below) or (sine gt above))) or
                ((cosine lt zero) and ((sine gt below) or (sine lt above)))
        }
    }
    solver.assert(violation)
}
