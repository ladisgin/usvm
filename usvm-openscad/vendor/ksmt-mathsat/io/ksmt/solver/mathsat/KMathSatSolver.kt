package io.ksmt.solver.mathsat

import io.ksmt.KContext
import io.ksmt.expr.KExpr
import io.ksmt.solver.KModel
import io.ksmt.solver.KSolver
import io.ksmt.solver.KSolverConfiguration
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.KSolverUnsupportedFeatureException
import io.ksmt.solver.KSolverUnsupportedParameterException
import io.ksmt.solver.KTheory
import io.ksmt.sort.KBoolSort
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

class KMathSatConfiguration internal constructor() : KSolverConfiguration {
    override fun setBoolParameter(param: String, value: Boolean) = unsupported(param)
    override fun setIntParameter(param: String, value: Int) = unsupported(param)
    override fun setStringParameter(param: String, value: String) = unsupported(param)
    override fun setDoubleParameter(param: String, value: Double) = unsupported(param)

    override fun optimizeForTheories(theories: Set<KTheory>?, quantifiersAllowed: Boolean) {
        if (quantifiersAllowed || theories?.any { it != KTheory.NRA && it != KTheory.LRA } == true) {
            unsupported("theories")
        }
    }

    private fun unsupported(name: String): Nothing =
        throw KSolverUnsupportedParameterException("Unsupported MathSAT parameter: $name")
}

/** A fresh MathSAT 5 QF_NRAT process per query. Build trigonometric terms with [trig]. */
class KMathSatSolver(
    private val ctx: KContext,
    executable: String = "mathsat",
    val trig: KMathSatTrig = KMathSatTrig(ctx)
) : KSolver<KMathSatConfiguration> {
    private val process = MathSatProcess(executable) { cancelled }
    private val assertions = arrayListOf<KExpr<KBoolSort>>()
    private val scopes = arrayListOf<Int>()
    private var last: MathSatAnswer? = null
    private var closed = false
    @Volatile private var cancelled = false

    init {
        require(trig.ctx === ctx) { "Foreign MathSAT trigonometric context" }
    }

    private fun resetResult() {
        check(!closed && ctx.isActive) { "Solver or KContext is closed" }
        last = null
    }

    override fun configure(configurator: KMathSatConfiguration.() -> Unit) {
        resetResult()
        KMathSatConfiguration().configurator()
    }

    override fun assert(expr: KExpr<KBoolSort>) {
        resetResult()
        ctx.ensureContextMatch(expr)
        assertions.add(expr)
    }

    override fun push() {
        resetResult()
        scopes.add(assertions.size)
    }

    override fun pop(n: UInt) {
        resetResult()
        require(n <= scopes.size.toUInt()) { "Insufficient assertion scopes" }
        if (n == 0u) return
        val start = scopes.size - n.toInt()
        assertions.subList(scopes[start], assertions.size).clear()
        scopes.subList(start, scopes.size).clear()
    }

    override fun check(timeout: Duration): KSolverStatus = checkWithAssumptions(emptyList(), timeout)

    override fun checkWithAssumptions(
        assumptions: List<KExpr<KBoolSort>>, timeout: Duration
    ): KSolverStatus {
        resetResult()
        cancelled = false
        val started = System.nanoTime()
        fun remaining() = timeout - (System.nanoTime() - started).nanoseconds
        ctx.ensureContextMatch(assumptions)
        val result = try {
            if (remaining() <= Duration.ZERO) unknown("MathSAT timeout")
            else process.solve(buildMathSatQuery(trig, assertions + assumptions), ::remaining)
        } catch (e: KSolverUnsupportedFeatureException) {
            unknown(e.message ?: "Unsupported MathSAT query")
        }
        val answer = when {
            cancelled -> unknown("MathSAT interrupted")
            remaining() <= Duration.ZERO -> unknown("MathSAT timeout")
            else -> result
        }
        last = answer
        return answer.status
    }

    override fun reasonOfUnknown(): String = last?.reason ?: error("No UNKNOWN result")

    override fun model(): KModel =
        throw KSolverUnsupportedFeatureException("MathSAT QF_NRAT model extraction is unsupported")

    override fun assertAndTrack(expr: KExpr<KBoolSort>): Unit =
        throw KSolverUnsupportedFeatureException("MathSAT adapter does not support tracked assertions")

    override fun unsatCore(): List<KExpr<KBoolSort>> =
        throw KSolverUnsupportedFeatureException("MathSAT adapter does not support unsat cores")

    override fun interrupt() {
        cancelled = true
        process.interrupt()
    }

    override fun close() {
        closed = true
        interrupt()
        assertions.clear()
        scopes.clear()
        last = null
    }
}
