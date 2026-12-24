package io.ksmt.solver.dreal

import io.ksmt.KContext
import io.ksmt.decl.KDecl
import io.ksmt.expr.KApp
import io.ksmt.expr.KConst
import io.ksmt.expr.KExpr
import io.ksmt.solver.KModel
import io.ksmt.solver.KSolver
import io.ksmt.solver.KSolverConfiguration
import io.ksmt.solver.KSolverException
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.KSolverUnsupportedFeatureException
import io.ksmt.solver.KSolverUnsupportedParameterException
import io.ksmt.solver.KTheory
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KRealSort
import io.ksmt.utils.cast
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

private const val DEFAULT_PRECISION = 0.001

data class KDRealInterval(val lower: Double, val upper: Double) {
    init {
        require(lower.isFinite() && upper.isFinite() && lower <= upper) { "Invalid dReal interval" }
    }
}

sealed class KDRealResult {
    object Unsat : KDRealResult()
    object UnverifiedUnsat : KDRealResult()
    data class Unknown(val reason: String) : KDRealResult()

    /** Raw dReal box. Rounding can invalidate even the weakened formula. Validate candidates independently. */
    data class DeltaSat(
        val precision: Double,
        val intervals: Map<KDecl<KRealSort>, KDRealInterval>
    ) : KDRealResult()
}

class KDRealConfiguration internal constructor() : KSolverConfiguration {
    var precision: Double = DEFAULT_PRECISION
        set(value) {
            require(value.isFinite() && value > 0) { "Expected a finite positive dReal precision" }
            field = value
        }

    override fun setDoubleParameter(param: String, value: Double) {
        if (param != "precision") unsupported(param)
        precision = value
    }

    override fun setBoolParameter(param: String, value: Boolean) = unsupported(param)
    override fun setIntParameter(param: String, value: Int) = unsupported(param)
    override fun setStringParameter(param: String, value: String) = unsupported(param)

    override fun optimizeForTheories(theories: Set<KTheory>?, quantifiersAllowed: Boolean) {
        if (quantifiersAllowed || theories?.any { it != KTheory.NRA && it != KTheory.LRA } == true) {
            unsupported("theories")
        }
    }

    private fun unsupported(name: String): Nothing =
        throw KSolverUnsupportedParameterException("Unsupported dReal parameter: $name")
}

/**
 * One dReal 4 process per check. Scopes and assumptions are maintained locally.
 * The only exact answer is UNSAT confirmed by a fresh independent solver.
 * Supply its factory via [unsatVerifier]. Without a verifier the raw negative
 * answer is UnverifiedUnsat and the ordinary KSolver API returns UNKNOWN.
 */
class KDRealSolver(
    private val ctx: KContext,
    executable: String = "dreal",
    private val unsatVerifier: ((KContext) -> KSolver<*>)? = null
) : KSolver<KDRealConfiguration> {
    private val process = DRealProcess(executable) { cancelled }
    private val assertions = arrayListOf<KExpr<KBoolSort>>()
    private val scopes = arrayListOf<Int>()
    private var precision = KDRealConfiguration().precision
    private var last: KDRealResult? = null
    private var closed = false
    private var verifying: KSolver<*>? = null
    @Volatile private var cancelled = false

    private fun resetResult() {
        check(!closed && ctx.isActive) { "Solver or KContext is closed" }
        last = null
    }

    override fun configure(configurator: KDRealConfiguration.() -> Unit) {
        resetResult()
        val config = KDRealConfiguration()
        config.precision = precision
        config.configurator()
        precision = config.precision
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

    fun checkInterval(
        timeout: Duration = Duration.INFINITE,
        assumptions: List<KExpr<KBoolSort>> = emptyList()
    ): KDRealResult {
        cancelled = false
        val started = System.nanoTime()
        fun remaining() = timeout - (System.nanoTime() - started).nanoseconds
        resetResult()
        ctx.ensureContextMatch(assumptions)
        if (cancelled) return KDRealResult.Unknown("dReal interrupted").also { last = it }
        if (remaining() <= Duration.ZERO) return KDRealResult.Unknown("dReal timeout").also { last = it }
        val terms = assertions + assumptions
        val result = try {
            val query = buildDRealQuery(ctx, terms)
            val raw = if (cancelled) KDRealResult.Unknown("dReal interrupted")
                else process.solve(query, precision, ::remaining)
            if (raw == KDRealResult.UnverifiedUnsat && unsatVerifier != null) {
                verifyUnsat(query, terms, unsatVerifier, ::remaining)
            } else raw
        } catch (e: KSolverUnsupportedFeatureException) {
            KDRealResult.Unknown(e.message ?: "Unsupported dReal query")
        }
        val answer = when {
            cancelled -> KDRealResult.Unknown("dReal interrupted")
            remaining() <= Duration.ZERO -> KDRealResult.Unknown("dReal timeout")
            else -> result
        }
        last = answer
        return answer
    }

    // dReal may fold intermediate constants in binary64 even if every
    // literal was representable. Recheck the original KSMT terms.
    private fun verifyUnsat(
        query: DRealQuery,
        terms: List<KExpr<KBoolSort>>,
        factory: (KContext) -> KSolver<*>,
        remaining: () -> Duration
    ): KDRealResult {
        if (cancelled || remaining().inWholeMilliseconds < 1L) return KDRealResult.UnverifiedUnsat
        return try {
            factory(ctx).use { solver ->
                solver.assert(verifierAssertions(query, terms))
                checkVerifier(solver, remaining)
            }
        } catch (_: KSolverException) {
            KDRealResult.UnverifiedUnsat
        } catch (_: LinkageError) {
            KDRealResult.UnverifiedUnsat
        } catch (_: RuntimeException) {
            KDRealResult.UnverifiedUnsat
        }
    }

    // JNI backends can identify symbols by spelling. Give each distinct KSMT
    // declaration its own name, including variables used only in assumptions.
    // The encoder already bounded the depth and size and checked the operators.
    // Rebuild via their declarations to avoid re-simplifying the input formula.
    private fun verifierAssertions(
        query: DRealQuery,
        terms: List<KExpr<KBoolSort>>
    ): List<KExpr<KBoolSort>> {
        val variables = mutableMapOf<KDecl<*>, KExpr<KRealSort>>()
        query.variables.forEach { (name, decl) ->
            variables[decl] = ctx.mkFreshConst(name, ctx.realSort)
        }
        fun rename(expr: KExpr<*>): KExpr<*> = when (expr) {
            is KConst<*> -> variables.getValue(expr.decl)
            is KApp<*, *> -> if (expr.args.isEmpty()) expr else expr.decl.apply(expr.args.map(::rename))
            else -> error("Unencoded dReal term")
        }
        return terms.map { rename(it).cast() }
    }

    private fun checkVerifier(solver: KSolver<*>, remaining: () -> Duration): KDRealResult {
        synchronized(this) { verifying = solver }
        try {
            val budget = remaining()
            return if (!cancelled && budget.inWholeMilliseconds >= 1L && solver.check(budget) == KSolverStatus.UNSAT) {
                KDRealResult.Unsat
            } else KDRealResult.UnverifiedUnsat
        } finally {
            synchronized(this) { verifying = null }
        }
    }

    override fun check(timeout: Duration): KSolverStatus = checkWithAssumptions(emptyList(), timeout)

    override fun checkWithAssumptions(
        assumptions: List<KExpr<KBoolSort>>, timeout: Duration
    ): KSolverStatus = when (checkInterval(timeout, assumptions)) {
        KDRealResult.Unsat -> KSolverStatus.UNSAT
        else -> KSolverStatus.UNKNOWN
    }

    override fun reasonOfUnknown(): String = when (val result = last) {
        is KDRealResult.DeltaSat -> "delta-sat with delta = ${result.precision}"
        is KDRealResult.Unknown -> result.reason
        KDRealResult.UnverifiedUnsat -> "Unverified dReal unsat"
        else -> error("No UNKNOWN result")
    }

    override fun model(): KModel =
        throw KSolverUnsupportedFeatureException("Use checkInterval for a dReal interval box")

    override fun assertAndTrack(expr: KExpr<KBoolSort>): Unit =
        throw KSolverUnsupportedFeatureException("dReal does not support tracked assertions")

    override fun unsatCore(): List<KExpr<KBoolSort>> =
        throw KSolverUnsupportedFeatureException("dReal does not provide unsat cores")

    override fun interrupt() {
        cancelled = true
        process.interrupt()
        synchronized(this) { verifying?.interrupt() }
    }

    override fun close() {
        closed = true
        interrupt()
        assertions.clear()
        scopes.clear()
        last = null
    }
}
