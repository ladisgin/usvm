package io.ksmt.solver.real

import io.ksmt.KContext
import io.ksmt.expr.KExpr
import io.ksmt.expr.KRealNumExpr
import io.ksmt.solver.KModel
import io.ksmt.solver.KSolver
import io.ksmt.solver.KSolverConfiguration
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.KSolverUnsupportedFeatureException
import io.ksmt.solver.KSolverUnsupportedParameterException
import io.ksmt.solver.KTheory
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KRealSort
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

class KRealSmtConfiguration internal constructor() : KSolverConfiguration {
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
        throw KSolverUnsupportedParameterException("Unsupported real solver parameter: $name")
}

/** One SMT-LIB process per check. Assertions and backtracking scopes live on the JVM. */
open class KRealSmtSolver internal constructor(
    private val ctx: KContext,
    executable: String,
    val trig: KRealTrig,
    private val dialect: RealDialect
) : KSolver<KRealSmtConfiguration> {
    private val process = RealProcess(executable, dialect.arguments)
    private val assertions = arrayListOf<KExpr<KBoolSort>>()
    private val scopes = arrayListOf<Int>()
    private var lastSatQuery: RealQuery? = null
    private var reason: String? = null
    private var closed = false

    /** Protocol status before applying the backend's policy for approximate answers. */
    var rawStatus: KSolverStatus? = null
        private set

    init {
        require(ctx === trig.ctx) { "Foreign trigonometric context" }
    }

    private fun ensureOpen() = check(!closed && ctx.isActive) { "Solver or KContext is closed" }

    private fun invalidate() {
        ensureOpen()
        lastSatQuery = null
        rawStatus = null
        reason = null
    }

    override fun configure(configurator: KRealSmtConfiguration.() -> Unit) {
        invalidate()
        KRealSmtConfiguration().configurator()
    }

    override fun assert(expr: KExpr<KBoolSort>) {
        invalidate()
        ctx.ensureContextMatch(expr)
        assertions.add(expr)
    }

    override fun push() {
        invalidate()
        scopes.add(assertions.size)
    }

    override fun pop(n: UInt) {
        invalidate()
        require(n <= scopes.size.toUInt()) { "Insufficient assertion scopes" }
        if (n == 0u) return
        val start = scopes.size - n.toInt()
        assertions.subList(scopes[start], assertions.size).clear()
        scopes.subList(start, scopes.size).clear()
    }

    /** Export active assertions without any transient checkWithAssumptions arguments. */
    fun toSmtLib(): String {
        ensureOpen()
        return RealQuery(ctx, dialect, assertions).script()
    }

    override fun check(timeout: Duration) = checkWithAssumptions(emptyList(), timeout)

    override fun checkWithAssumptions(
        assumptions: List<KExpr<KBoolSort>>,
        timeout: Duration
    ): KSolverStatus {
        process.begin()
        val started = System.nanoTime()
        invalidate()
        ctx.ensureContextMatch(assumptions)
        fun remaining() = timeout - (System.nanoTime() - started).nanoseconds
        return try {
            process.validate(remaining())
            val query = RealQuery(ctx, dialect, assertions + assumptions)
            val answer = process.run(query.script(), ::remaining)
            process.validate(remaining())
            record(query, answer)
        } catch (e: KSolverUnsupportedFeatureException) {
            unknown(e.message ?: "Unsupported expression")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            unknown("Solver interrupted")
        } catch (e: IOException) {
            unknown(e.message ?: "Solver I/O failure")
        } catch (_: SecurityException) {
            unknown("Cannot access solver")
        }
    }

    private fun record(query: RealQuery, answer: String): KSolverStatus = when (answer) {
        "sat" -> {
            rawStatus = KSolverStatus.SAT
            lastSatQuery = query
            if (query.transcendental && !dialect.trustTranscendentalSat) {
                unknown("Transcendental SAT requires independent validation")
            } else KSolverStatus.SAT
        }
        "unsat" -> KSolverStatus.UNSAT.also { rawStatus = it }
        "unknown" -> unknown("Solver returned unknown")
        else -> unknown("Unexpected solver response")
    }

    private fun unknown(message: String): KSolverStatus {
        if (rawStatus == null) rawStatus = KSolverStatus.UNKNOWN
        reason = message
        return KSolverStatus.UNKNOWN
    }

    /**
     * Recheck the last raw SAT query, including its assumptions, for one rational candidate.
     * Separate calls may select different models. A symbolic value or failure returns null.
     */
    fun getRationalValue(variable: KExpr<KRealSort>, timeout: Duration): KRealNumExpr? {
        ensureOpen()
        ctx.ensureContextMatch(variable)
        val query = lastSatQuery ?: return null
        val name = query.name(variable) ?: return null
        process.begin()
        val started = System.nanoTime()
        fun remaining() = timeout - (System.nanoTime() - started).nanoseconds
        return try {
            val response = process.run(query.script(name), ::remaining)
            parseRealValue(ctx, response, name).also { process.validate(remaining()) }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: KSolverUnsupportedFeatureException) {
            null
        }
    }

    override fun reasonOfUnknown(): String = reason ?: error("No UNKNOWN result")

    override fun model(): KModel =
        throw KSolverUnsupportedFeatureException("Use getRationalValue for a single candidate")

    override fun assertAndTrack(expr: KExpr<KBoolSort>): Unit =
        throw KSolverUnsupportedFeatureException("Tracked assertions are unsupported")

    override fun unsatCore(): List<KExpr<KBoolSort>> =
        throw KSolverUnsupportedFeatureException("Unsat cores are unsupported")

    override fun interrupt() = process.interrupt()

    override fun close() {
        closed = true
        interrupt()
        assertions.clear()
        scopes.clear()
        lastSatQuery = null
        rawStatus = null
        reason = null
    }
}
