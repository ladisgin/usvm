package org.usvm.openscad

import java.math.BigDecimal
import kotlin.math.abs

/** Exact sequence of monotone binary64 instructions on one input. The
 * sequence is part of the leaf key: two equal affine enclosures need not
 * round at the same inputs. Never turn separate instructions into an FMA. */
@ConsistentCopyVisibility
internal data class RoundedMotion private constructor(
    val input: RealInput,
    private val steps: List<Step>,
) {
    constructor(input: RealInput) : this(input, emptyList())

    companion object {
        // A nonzero dyadic is an odd integer times 2^power.
        // BigDecimal stores the numerator over 2^scale * 5^scale.
        private fun BigDecimal.power() =
            if (signum() == 0) Int.MAX_VALUE else unscaledValue().lowestSetBit - scale()

        /** Keep the common prefix rounded exactly as in SCAD. Every remaining
         * operation must be exact on its input lattice. Only then is the sum
         * affine in that prefix and hence monotone, even with opposite signs. */
        fun combine(terms: List<Pair<RoundedMotion, BigDecimal>>): ((Double) -> BigDecimal)? {
            val first = terms.firstOrNull()?.first ?: return null
            if (terms.any { it.first.input != first.input }) return null
            val shared = first.steps.indices.takeWhile { i ->
                terms.all { it.first.steps.getOrNull(i) == first.steps[i] }
            }.size
            val prefix = RoundedMotion(first.input, first.steps.take(shared))
            val a = prefix.at(first.input.domain.lower)
            val b = prefix.at(first.input.domain.upper)
            if (!a.isFinite() || !b.isFinite()) return null
            // The smallest spacing over the prefix range divides all its values.
            val nearest = 0.0.coerceIn(minOf(a, b), maxOf(a, b))
            val spacing = BigDecimal(Math.ulp(nearest))
            var slope = BigDecimal.ZERO
            var offset = BigDecimal.ZERO
            for ((motion, weight) in terms) {
                var m = BigDecimal.ONE
                var c = BigDecimal.ZERO
                for (step in motion.steps.drop(shared)) {
                    val k = BigDecimal(step.k)
                    when (step.op) {
                        "+" -> c += k
                        "-" -> c -= k
                        "reverseMinus" -> {
                            m = -m
                            c = k - c
                        }
                        "*" -> {
                            m *= k
                            c *= k
                        }
                        "/" -> {
                            // Division by a power of two keeps both coefficients dyadic.
                            if (abs(step.k) != Math.scalb(1.0, k.power())) return null
                            m = m.divide(k)
                            c = c.divide(k)
                        }
                        else -> return null
                    }
                    // Preserving or flipping the sign is exact for every finite
                    // binary64, even when a range crosses zero. Later operations
                    // must still pass the lattice test with the updated m and c.
                    if ((step.op == "*" || step.op == "/") && abs(step.k) == 1.0) continue
                    // Each intermediate value is an integer multiple of 2^p.
                    // Multipliers up to and including 2^53 fit exactly. Check
                    // the unrounded endpoints to catch ties at a binade edge.
                    val p = minOf((m * spacing).power(), c.power())
                    if (p < -1074) return null
                    val limit = if (p >= 971) Double.MAX_VALUE else Math.scalb(1.0, p + 53)
                    val peak = maxOf((m * BigDecimal(a) + c).abs(), (m * BigDecimal(b) + c).abs())
                    if (peak > BigDecimal(limit)) return null
                }
                slope += weight * m
                offset += weight * c
            }
            return { x -> slope * BigDecimal(prefix.at(x)) + offset }
        }
    }

    private data class Step(val op: String, val k: Double) {
        fun apply(x: Double): Double = when (op) {
            "+" -> x + k
            "-" -> x - k
            "reverseMinus" -> k - x
            "*" -> x * k
            "/" -> x / k
            else -> error("Unsupported scalar operation")
        }
    }

    fun at(x: Double): Double = steps.fold(x) { value, step -> step.apply(value) }

    // Replay the argument of a trigonometric function in real arithmetic.
    fun <T> fold(initial: T, combine: (T, String, Double) -> T): T =
        steps.fold(initial) { value, step -> combine(value, step.op, step.k) }

    fun append(op: String, k: Double, constantFirst: Boolean = false): RoundedMotion? {
        if (steps.size >= 16 || !k.isFinite()) return null
        val operation = when (op) {
            "+", "*" -> op
            "-" -> if (constantFirst) "reverseMinus" else op
            "/" -> if (constantFirst || k == 0.0) return null else op
            else -> return null
        }
        val result = RoundedMotion(input, steps + Step(operation, k))
        // Facts can narrow the operand. A later search over the entire
        // original domain still requires finite endpoints at every step.
        return result.takeIf { it.at(input.domain.lower).isFinite() && it.at(input.domain.upper).isFinite() }
    }
}
