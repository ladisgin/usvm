package org.usvm.approximation

import io.ksmt.KContext
import io.ksmt.expr.KExpr
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KRealSort
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** SAT and DELTA_SAT refer to an enclosure. Their models are only suggestions for concrete replay. */
data class RealPathAnswer(val status: TheoryAnswer, val candidate: Map<String, Double> = emptyMap())

/** Implementations must return UNSAT only for a certified contradiction of the supplied terms.
 * All terms belong to the given context and expire on return. */
fun interface RealPathOracle {
    fun check(
        ctx: KContext,
        constraints: List<KExpr<KBoolSort>>,
        inputs: Map<String, KExpr<KRealSort>>,
        timeout: Duration,
    ): RealPathAnswer
}

/**
 * A deterministic scalar computation. Bounds must enclose every finite result on the current path.
 * Store the actual instructions, including intermediate rounding, in the expression identity.
 */
sealed class RealPathTerm(val size: Int) {
    data class Input(val name: String, val domain: RealInterval) : RealPathTerm(1)
    data class Literal(val value: Double) : RealPathTerm(1) {
        init { require(value.isFinite()) }
    }

    enum class Op { ADD, SUB, MUL, DIV }
    data class Binary(
        val op: Op, val left: RealPathTerm, val right: RealPathTerm, val bounds: RealInterval,
    ) : RealPathTerm(1 + left.size + right.size) {
        init {
            require(size <= MAX_SIZE)
            require(op != Op.DIV || right is Literal && right.value != 0.0)
        }
    }

    /** Degree sine/cosine with the same error guarantee as RealInterval. */
    data class Wave(val sine: Boolean, val argument: RealPathTerm, val bounds: RealInterval) :
        RealPathTerm(1 + argument.size) {
        init { require(size <= MAX_SIZE) }
    }

    companion object {
        // Count occurrences, including repeated arguments, to bound structural hashing.
        const val MAX_SIZE = 48
    }
}

enum class RealRelation { LT, LE, EQ, NE, GE, GT }

data class RealPathCondition(
    val left: RealPathTerm, val relation: RealRelation, val right: RealPathTerm, val truth: Boolean = true,
) {
    companion object {
        const val MAX_CONDITIONS = 32
    }
}

private typealias Scalar = KExpr<KRealSort>

/** Test domain AND path AND branch. Each rounded result is a bounded real with a fresh error.
 * For a negative branch negate the comparison only, keeping all enclosure constraints asserted. */
fun RealPathOracle.checkPath(conditions: List<RealPathCondition>, timeout: Duration): RealPathAnswer {
    if (conditions.isEmpty() || conditions.size > RealPathCondition.MAX_CONDITIONS || timeout.inWholeMilliseconds < 1) {
        return RealPathAnswer(TheoryAnswer.UNKNOWN)
    }
    val start = System.nanoTime()
    fun remaining() = timeout - (System.nanoTime() - start).nanoseconds
    val answer = KContext(simplificationMode = KContext.SimplificationMode.NO_SIMPLIFY).use { ctx ->
        val encoding = RealPathEncoding(ctx)
        for (condition in conditions) encoding.constrain(condition)
        val budget = remaining()
        if (encoding.ambiguousInputs || budget.inWholeMilliseconds < 1) return RealPathAnswer(TheoryAnswer.UNKNOWN)
        check(ctx, encoding.constraints, encoding.inputs, budget)
    }
    return if (remaining().isPositive()) answer else RealPathAnswer(TheoryAnswer.UNKNOWN)
}

private class RealPathEncoding(private val ctx: KContext) {
    val constraints = mutableListOf<KExpr<KBoolSort>>()
    val inputs = linkedMapOf<String, Scalar>()
    var ambiguousInputs = false
        private set
    private val values = mutableMapOf<RealPathTerm, Scalar>()
    private val sines = mutableMapOf<RealPathTerm, Scalar>()
    private val cosines = mutableMapOf<RealPathTerm, Scalar>()
    private var nextId = 0

    // Use the exact binary64 rational, even for subnormals and numbers close to a comparison boundary.
    private fun number(x: Double): Scalar = with(ctx) {
        val decimal = BigDecimal(x)
        val numerator = decimal.unscaledValue()
        val denominator = BigInteger.TEN.pow(decimal.scale())
        val common = numerator.gcd(denominator)
        mkRealNum(mkIntNum(numerator / common), mkIntNum(denominator / common))
    }

    private fun bounded(bounds: RealInterval): Scalar = with(ctx) {
        val v = mkConst("p${nextId++}", realSort)
        constraints.add(number(bounds.lower) le v)
        constraints.add(v le number(bounds.upper))
        v
    }

    private fun scalar(term: RealPathTerm): Scalar = with(ctx) {
        values[term]?.let { return it }
        val value = when (term) {
            is RealPathTerm.Input -> {
                // Equal inputs were already interned by value. Seeing the same
                // name again here means the two declarations disagree on its domain.
                if (term.name in inputs) ambiguousInputs = true
                inputs.getOrPut(term.name) { bounded(term.domain) }
            }
            is RealPathTerm.Literal -> number(term.value)
            is RealPathTerm.Binary -> {
                val a = scalar(term.left)
                val b = scalar(term.right)
                val exact = when (term.op) {
                    RealPathTerm.Op.ADD -> a + b
                    RealPathTerm.Op.SUB -> a - b
                    RealPathTerm.Op.MUL -> a * b
                    RealPathTerm.Op.DIV -> a / b
                }
                val rounded = bounded(term.bounds)
                // A full ulp of the largest possible rounded magnitude covers the rounding
                // error, including at zero, in the subnormal range and at binade boundaries.
                val error = number(Math.ulp(maxOf(abs(term.bounds.lower), abs(term.bounds.upper))))
                constraints.add((exact - error) le rounded)
                constraints.add(rounded le (exact + error))
                rounded
            }
            is RealPathTerm.Wave -> {
                scalar(term.argument)
                val wave = bounded(term.bounds)
                val same = if (term.sine) sines else cosines
                val other = if (term.sine) cosines else sines
                same[term.argument] = wave
                other[term.argument]?.let { paired ->
                    // The argument is the same rounded computation. Independent angles must
                    // never share a circle constraint. Each component can err by e, giving
                    // |s² + c² - 1| <= 4e + 2e² < 5e. The angle itself remains abstract.
                    val sum = wave * wave + paired * paired
                    val slack = 5 * RealInterval.TRIG_ERROR
                    constraints.add(number(1.0 - slack) le sum)
                    constraints.add(sum le number(1.0 + slack))
                }
                wave
            }
        }
        values[term] = value
        value
    }

    fun constrain(condition: RealPathCondition) = with(ctx) {
        val a = scalar(condition.left)
        val b = scalar(condition.right)
        val test = when (condition.relation) {
            RealRelation.LT -> a lt b
            RealRelation.LE -> a le b
            RealRelation.EQ -> mkEq(a, b)
            RealRelation.NE -> mkNot(mkEq(a, b))
            RealRelation.GE -> b le a
            RealRelation.GT -> b lt a
        }
        constraints.add(if (condition.truth) test else mkNot(test))
    }
}
