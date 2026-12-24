package org.usvm.openscad

import io.ksmt.KContext
import io.ksmt.expr.KConst
import io.ksmt.expr.KExpr
import io.ksmt.expr.KRealNumExpr
import io.ksmt.solver.KSolverException
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.dreal.KDRealResult
import io.ksmt.solver.dreal.KDRealSolver
import io.ksmt.solver.z3.KZ3Solver
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KRealSort
import io.ksmt.utils.ArithUtils.bigIntegerValue
import org.usvm.approximation.RealPathAnswer
import org.usvm.approximation.RealPathOracle
import org.usvm.approximation.TheoryAnswer
import java.math.BigDecimal
import java.math.MathContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Only verified UNSAT can exclude a branch. A rational model or a delta box supplies a replay hint. */
internal class PathSolverBackend(
    private val name: String,
    private val executable: String = System.getenv("USVM_${name.uppercase()}") ?: name,
) : RealPathOracle {
    private val unknown = RealPathAnswer(TheoryAnswer.UNKNOWN)

    override fun check(
        ctx: KContext,
        constraints: List<KExpr<KBoolSort>>,
        inputs: Map<String, KExpr<KRealSort>>,
        timeout: Duration,
    ): RealPathAnswer {
        // Share one deadline across the external query, model extraction and the JNI cross-check.
        val start = System.nanoTime()
        fun remaining() = timeout - (System.nanoTime() - start).nanoseconds
        if (timeout.inWholeMilliseconds < 1 || Thread.currentThread().isInterrupted) return unknown
        val answer = try {
            if (executable.isBlank()) return unknown
            when (name) {
                "cvc5", "z3" -> openRealSolver(ctx, name, executable).use { solver ->
                    solver.assert(constraints)
                    val budget = remaining()
                    if (budget.inWholeMilliseconds < 1) return unknown
                    val status = solver.check(budget)
                    if (status == KSolverStatus.UNKNOWN || remaining().inWholeMilliseconds < 1) return unknown
                    if (status == KSolverStatus.SAT && inputs.size == 1) {
                        val (key, variable) = inputs.entries.single()
                        val value = solver.getRationalValue(variable, remaining())?.asHint() ?: return unknown
                        RealPathAnswer(TheoryAnswer.SAT, mapOf(key to value))
                    } else {
                        verify(ctx, constraints, inputs, status, ::remaining)
                    }
                }
                "dreal" -> KDRealSolver(ctx, executable, ::KZ3Solver).use { solver ->
                    solver.configure { precision = 1e-6 }
                    solver.assert(constraints)
                    when (val result = solver.checkInterval(remaining())) {
                        KDRealResult.Unsat -> RealPathAnswer(TheoryAnswer.UNSAT)
                        KDRealResult.UnverifiedUnsat, is KDRealResult.Unknown -> unknown
                        is KDRealResult.DeltaSat -> {
                            val point = inputs.mapValues { (_, variable) ->
                                val decl = (variable as? KConst<KRealSort>)?.decl ?: return unknown
                                val (lo, hi) = result.intervals[decl] ?: return unknown
                                if (lo == hi) lo else (lo * .5 + hi * .5).coerceIn(lo, hi)
                            }
                            RealPathAnswer(TheoryAnswer.DELTA_SAT, point)
                        }
                    }
                }
                else -> unknown
            }
        } catch (_: KSolverException) {
            unknown
        } catch (_: LinkageError) {
            // A missing local solver must also disable pruning by the external one.
            unknown
        } catch (_: RuntimeException) {
            unknown
        }
        return if (remaining().isPositive() && !Thread.currentThread().isInterrupted) answer else unknown
    }

    // Reuse the original terms in a fresh solver. For multiple inputs request one joint model:
    // independent get-value invocations can select mutually incompatible solutions.
    private fun verify(
        ctx: KContext,
        constraints: List<KExpr<KBoolSort>>,
        inputs: Map<String, KExpr<KRealSort>>,
        expected: KSolverStatus,
        remaining: () -> Duration,
    ): RealPathAnswer = KZ3Solver(ctx).use { verifier ->
        verifier.assert(constraints)
        val budget = remaining()
        if (budget.inWholeMilliseconds < 1 || verifier.check(budget) != expected) return unknown
        if (expected == KSolverStatus.UNSAT) return RealPathAnswer(TheoryAnswer.UNSAT)
        if (expected != KSolverStatus.SAT || !remaining().isPositive()) return unknown
        verifier.model().use { model ->
            val point = inputs.mapValues { (_, variable) ->
                val value = model.eval(variable, isComplete = true) as? KRealNumExpr ?: return unknown
                value.asHint() ?: return unknown
            }
            RealPathAnswer(TheoryAnswer.SAT, point)
        }
    }

    private fun KRealNumExpr.asHint(): Double? {
        val n = BigDecimal(numerator.bigIntegerValue)
        val d = BigDecimal(denominator.bigIntegerValue)
        if (d.signum() <= 0) return null
        return n.divide(d, MathContext.DECIMAL128).toDouble().takeIf { it.isFinite() }
    }
}
