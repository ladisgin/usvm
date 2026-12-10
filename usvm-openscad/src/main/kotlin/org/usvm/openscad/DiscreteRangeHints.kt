package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

internal data class IntervalSplitHint(val input: String, val leftUpper: Double)

/**
 * A split suggestion for a variable range operand. Track only short, one-input
 * scalar computations involving floor/ceil. Replaying this expression to locate a
 * boundary does not execute the model, call geometry, or discharge any property.
 * Both children must be independently assessed, even when the expression is not
 * monotone or another execution path computes a different range.
 */
internal object DiscreteRangeHints {
    private data class Expr(
        val axis: RealInput, val depth: Int, val discrete: Boolean, val eval: (Double) -> Double,
    )
    private val current = ThreadLocal<IdentityHashMap<Any, Expr>>()

    fun <T> withTracking(block: () -> T): T {
        val previous = current.get()
        current.set(IdentityHashMap())
        try {
            return block()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    private fun expression(table: IdentityHashMap<Any, Expr>, v: Any?): Expr? =
        table[v] ?: (v as? AffineValue)?.input?.let { Expr(it, 0, false) { x -> x } }

    fun record(op: String, args: List<Any?>, result: Any?) {
        val table = current.get() ?: return
        if (result !is AffineValue && result !is RealInterval) return
        if (table.size >= 8192 || table.containsKey(result)) return
        val operands = if (op == "min" || op == "max") (args.singleOrNull() as? List<*>) ?: args else args
        val i = operands.indexOfFirst { it !is Number }
        if (i < 0 || operands.indices.any { it != i && operands[it] !is Number }) return
        val source = expression(table, operands[i]) ?: return
        if (source.depth >= 64 || result === operands[i]) return
        val f: (Double) -> Double = when (op) {
            "min", "max" -> {
                val constants = operands.filterIsInstance<Number>().map { it.toDouble() }
                if (constants.any { !it.isFinite() }) return
                if (constants.isEmpty()) { x -> x }
                else {
                    val k = if (op == "min") constants.min() else constants.max()
                    if (op == "min") { x -> minOf(x, k) } else { x -> maxOf(x, k) }
                }
            }
            else -> when (operands.size) {
                1 -> when (op) {
                    "+" -> { x -> x }
                    "-" -> { x -> -x }
                    "abs" -> ::abs
                    "ceil" -> ::ceil
                    "floor" -> ::floor
                    else -> return
                }
                2 -> {
                    val k = (operands[1 - i] as Number).toDouble()
                    if (!k.isFinite()) return
                    when (op) {
                        "+" -> { x -> x + k }
                        "-" -> if (i == 0) { x -> x - k } else { x -> k - x }
                        "*" -> { x -> x * k }
                        "/" -> if (i == 0) { x -> x / k } else { x -> k / x }
                        else -> return
                    }
                }
                else -> return
            }
        }
        table[result] = Expr(source.axis, source.depth + 1, source.discrete || op == "floor" || op == "ceil") { x ->
            f(source.eval(x))
        }
    }

    fun suggest(value: Any?): IntervalSplitHint? {
        val expr = expression(current.get() ?: return null, value) ?: return null
        if (!expr.discrete) return null
        val axis = expr.axis
        val lo = axis.domain.lower
        val hi = axis.domain.upper
        val first = expr.eval(lo)
        val last = expr.eval(hi)
        if (lo >= hi || !first.isFinite() || !last.isFinite() || first == last) return null
        // Sort IEEE bits as signed longs, so bisection needs at most 64 cheap
        // expression evaluations even for subnormal bounds or opposite signs.
        fun ordered(bits: Long) = if (bits < 0) bits xor Long.MAX_VALUE else bits
        var lower = ordered(lo.toRawBits())
        var upper = ordered(hi.toRawBits())
        while (lower + 1 < upper) {
            val middle = (lower and upper) + ((lower xor upper) shr 1)
            val next = expr.eval(Double.fromBits(ordered(middle)))
            if (!next.isFinite()) return null
            if (next == first) lower = middle else upper = middle
        }
        val cut = Double.fromBits(ordered(lower))
        return if (cut >= lo && cut < hi) IntervalSplitHint(axis.name, cut) else null
    }
}
