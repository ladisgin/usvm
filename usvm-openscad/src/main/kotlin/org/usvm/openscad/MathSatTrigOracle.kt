package org.usvm.openscad

import io.ksmt.KContext
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.mathsat.KMathSatSolver
import org.usvm.approximation.AngleUnit
import org.usvm.approximation.TheoryAnswer
import org.usvm.approximation.TrigRangeOracle
import org.usvm.approximation.TrigRangeQuery
import org.usvm.approximation.TrigonometricFunction
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class MathSatTrigOracle(
    private val executable: String = System.getenv("USVM_MATHSAT") ?: "mathsat",
    private val timeout: Duration = 5.seconds,
    private val onUnknown: (String) -> Unit = {},
) : TrigRangeOracle {
    override fun check(query: TrigRangeQuery): TheoryAnswer {
        fun unknown(reason: String): TheoryAnswer {
            onUnknown(reason)
            return TheoryAnswer.UNKNOWN
        }
        if (executable.isBlank()) return unknown("Missing MathSAT executable")
        if (query.function == TrigonometricFunction.TAN) {
            try {
                if (query.unit == AngleUnit.DEGREES) query.argument.tanDegrees() else query.argument.tanRadians()
            } catch (_: ArithmeticException) {
                return unknown("Tangent domain may contain a pole")
            }
        }
        return KContext(simplificationMode = KContext.SimplificationMode.NO_SIMPLIFY).use { ctx ->
            KMathSatSolver(ctx, executable).use { solver ->
                with(ctx) {
                    // Quantify over radians, converting both endpoints by the same
                    // positive exact factor. This avoids a nonlinear variable * pi.
                    val theta = mkConst("radians", realSort)
                    fun endpoint(value: Double) = idealSmtNumber(value).let {
                        if (query.unit == AngleUnit.DEGREES) solver.trig.radians(it) else it
                    }
                    solver.assert(endpoint(query.argument.lower) le theta)
                    solver.assert(theta le endpoint(query.argument.upper))
                    val lower = idealSmtNumber(query.enclosure.lower)
                    val upper = idealSmtNumber(query.enclosure.upper)
                    val sine = solver.trig.sin(theta)
                    val cosine = solver.trig.cos(theta)
                    val outside = when (query.function) {
                        TrigonometricFunction.SIN -> (sine lt lower) or (sine gt upper)
                        TrigonometricFunction.COS -> (cosine lt lower) or (cosine gt upper)
                        TrigonometricFunction.TAN -> {
                            // Division by a symbolic term is deliberately excluded from the
                            // encoder. Either sign is possible. A pole also defeats certification.
                            val zero = mkRealNum(0)
                            val below = lower * cosine
                            val above = upper * cosine
                            (cosine eq zero) or
                                ((cosine gt zero) and ((sine lt below) or (sine gt above))) or
                                ((cosine lt zero) and ((sine gt below) or (sine lt above)))
                        }
                    }
                    solver.assert(outside)
                    when (solver.check(timeout)) {
                        KSolverStatus.UNSAT -> TheoryAnswer.UNSAT
                        KSolverStatus.SAT -> TheoryAnswer.SAT
                        KSolverStatus.UNKNOWN -> unknown(solver.reasonOfUnknown())
                    }
                }
            }
        }
    }
}
