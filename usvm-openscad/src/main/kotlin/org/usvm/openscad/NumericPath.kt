package org.usvm.openscad

import com.google.gson.JsonObject
import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import org.usvm.approximation.RealPathAnswer
import org.usvm.approximation.RealPathCondition
import org.usvm.approximation.RealPathOracle
import org.usvm.approximation.RealPathTerm
import org.usvm.approximation.RealRelation
import org.usvm.approximation.RealTheoryBackend
import org.usvm.approximation.TheoryAnswer
import org.usvm.approximation.checkPath
import java.math.BigDecimal
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

private fun term(value: Any?): RealPathTerm? = when (value) {
    is RealPathTerm -> value
    is RealInput -> RealPathTerm.Input(value.name, value.domain)
    is AffineValue -> term(value.input) ?: value.pathTerm
    is Number -> value.toDouble().takeIf(Double::isFinite)?.let { RealPathTerm.Literal(it) }
    else -> null
}

// Only the outer, rounded scalar instruction gets an expression. An unrounded
// intermediate in a dot product may instead be consumed by an FMA.
internal fun trackPathTerm(
    op: String, args: List<Any?>, backend: RealTheoryBackend, result: Any?,
): Any? {
    if (result !is AffineValue && result !is RealInterval) return result
    if (result is AffineValue && result.input != null) return result
    val bounds = intervalBoundsOrNull(result) ?: return result
    val first = term(args.firstOrNull()) ?: return result
    val expression = when {
        args.size == 1 && (op == "sin" || op == "cos") && backend === IntervalRealTheory -> {
            if (first.size >= RealPathTerm.MAX_SIZE) return result
            RealPathTerm.Wave(op == "sin", first, bounds)
        }
        args.size == 1 && op == "-" -> {
            if (first.size + 2 > RealPathTerm.MAX_SIZE) return result
            RealPathTerm.Binary(RealPathTerm.Op.SUB, RealPathTerm.Literal(0.0), first, bounds)
        }
        args.size == 2 -> {
            val second = term(args[1]) ?: return result
            if (first.size + second.size >= RealPathTerm.MAX_SIZE) return result
            val operator = when (op) {
                "+" -> RealPathTerm.Op.ADD
                "-" -> RealPathTerm.Op.SUB
                "*" -> RealPathTerm.Op.MUL
                "/" -> if (second is RealPathTerm.Literal && second.value != 0.0) RealPathTerm.Op.DIV else return result
                else -> return result
            }
            RealPathTerm.Binary(operator, first, second, bounds)
        }
        else -> return result
    }
    if (result is AffineValue) return result.copy(pathTerm = expression)
    // Preserve the entire residual of a nonlinear interval as an affine leaf.
    val hi = BigDecimal(bounds.upper)
    val middle = (BigDecimal(bounds.lower) + hi).divide(BigDecimal(2))
    return AffineValue(bounds, emptyMap(), middle, hi - middle, pathTerm = expression)
}

/** One budget per analysis, including all re-evaluations of smaller boxes. */
internal class PathSolverSession(
    private val name: String,
    limits: JsonObject?,
    private val oracle: RealPathOracle = PathSolverBackend(name),
) {
    companion object {
        const val MAX_CHECKS = 64
        const val MAX_MILLIS = 5000
    }

    private val limit = limits?.get("maxPathChecks")?.asInt ?: MAX_CHECKS
    private var remaining = (limits?.get("maxPathMillis")?.asInt ?: MAX_MILLIS).milliseconds
    private var checks = 0
    private var pruned = 0
    private var sat = 0
    private var deltaSat = 0
    private var unknown = 0
    private var exhausted = false

    fun check(conditions: List<RealPathCondition>): RealPathAnswer {
        if (checks >= limit || remaining.inWholeMilliseconds < 1) {
            exhausted = true
            return RealPathAnswer(TheoryAnswer.UNKNOWN)
        }
        val start = System.nanoTime()
        val result = oracle.checkPath(conditions, minOf(remaining, 2.seconds))
        remaining -= (System.nanoTime() - start).nanoseconds
        checks++
        when (result.status) {
            TheoryAnswer.UNSAT -> pruned++
            TheoryAnswer.SAT -> sat++
            TheoryAnswer.DELTA_SAT -> deltaSat++
            TheoryAnswer.UNKNOWN -> unknown++
        }
        return result
    }

    fun report() = JsonObject().apply {
        addProperty("solver", name)
        addProperty("checks", checks)
        addProperty("pruned", pruned)
        addProperty("sat", sat)
        addProperty("deltaSat", deltaSat)
        addProperty("unknown", unknown)
        addProperty("budgetExhausted", exhausted)
        addProperty("remainingChecks", limit - checks)
        addProperty("remainingMillis", remaining.inWholeMilliseconds.coerceAtLeast(0))
    }
}

internal class NumericSplit(
    val condition: RealPathCondition,
    val yes: RealPathAnswer,
    val no: RealPathAnswer,
)

/** Each fork gets an immutable prefix. Solver models never restrict an input domain. */
internal class NumericPath(
    private val session: PathSolverSession,
    private val conditions: List<RealPathCondition> = emptyList(),
    private val hint: Map<String, Double> = emptyMap(),
) {
    fun compare(op: String, left: Any, right: Any, mask: Int, simple: Boolean): Boolean? {
        if (conditions.size >= RealPathCondition.MAX_CONDITIONS) return null
        val relation = when (op) {
            "<" -> RealRelation.LT
            "<=" -> RealRelation.LE
            "==" -> RealRelation.EQ
            "!=" -> RealRelation.NE
            ">=" -> RealRelation.GE
            ">" -> RealRelation.GT
            else -> return null
        }
        val condition = RealPathCondition(term(left) ?: return null, relation, term(right) ?: return null)
        // First try to refute the assertion. Negation applies only to this guard.
        val no = session.check(conditions + condition.copy(truth = false))
        if (no.status == TheoryAnswer.UNSAT) return true
        val yes = session.check(conditions + condition)
        if (yes.status == TheoryAnswer.UNSAT) return false
        // Keep both paths if either side has a model to try. Two inconclusive
        // answers preserve the old policy, including order splits on direct inputs.
        if (!simple && no.status == TheoryAnswer.UNKNOWN && yes.status == TheoryAnswer.UNKNOWN) return null
        throw OrderSplit(left, right, mask, NumericSplit(condition, yes, no))
    }

    fun follow(split: NumericSplit?, truth: Boolean): NumericPath {
        if (split == null) return this
        val answer = if (truth) split.yes else split.no
        return NumericPath(session, conditions + split.condition.copy(truth = truth), answer.candidate)
    }

    fun probe(values: Map<String, Any>, facts: OrderFacts): Map<String, RealInterval>? {
        if (hint.isEmpty()) return null
        return hint.mapValues { (name, value) ->
            val input = (values[name] as? AffineValue)?.input ?: return null
            val domain = facts.domain(input)
            if (!value.isFinite() || value !in domain.lower..domain.upper) return null
            RealInterval(value, value)
        }
    }
}
