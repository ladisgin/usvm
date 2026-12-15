package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.ceil

private const val FIRST_INTEGRAL_BINADE = 4503599627370496.0 // 2^52

/** A monotone, integer-valued operation on a direct binary64 input. Keep
 * its identity when the result is stored before a guard or a geometry node.
 * Numerical bounds alone would include every fraction between two steps. */
internal data class DiscreteInput(
    val operation: String,
    val input: RealInput,
    val negated: Boolean = false,
) : ScalarOrigin {
    init {
        require(operation == "sign" || operation == "round")
    }

    // The order graph keeps closed bounds. A strict guard can remove an
    // endpoint only on the input itself, never on a rounded affine expression.
    fun argument(facts: OrderFacts): RealInterval {
        val domain = facts.domain(input)
        if (domain.lower == domain.upper) return domain
        val x = AffineValue.input(input.name, input.domain)
        fun excluded(edge: Double) = facts.compare("!=", x, edge, split = false) == true
        val low = if (excluded(domain.lower)) Math.nextUp(domain.lower) else domain.lower
        val high = if (excluded(domain.upper)) Math.nextDown(domain.upper) else domain.upper
        // An infeasible path can exclude every representable input.
        return if (low <= high) RealInterval(low, high) else domain
    }

    fun narrow(facts: OrderFacts, original: RealInterval): RealInterval {
        val domain = argument(facts)
        fun image(x: Double) = ValueOperations.apply(operation, listOf(x)) as Double
        val low = maxOf(original.lower, if (negated) -image(domain.upper) else image(domain.lower))
        val high = minOf(original.upper, if (negated) -image(domain.lower) else image(domain.upper))
        return if (low <= high) RealInterval(low, high) else original
    }

    /** Pull a comparison back to the original input. At most two order
     * splits are needed even for a domain spanning billions of round steps.
     * Both maps are odd in numeric comparisons, so f(x)>k iff f(-x)<-k. */
    fun compare(relation: String, k: Double, facts: OrderFacts): Boolean {
        val x = AffineValue.input(input.name, input.domain)
        fun test(op: String, bound: Double): Boolean {
            val d = facts.domain(input)
            compare(op, d, RealInterval(bound, bound))?.let { return it }
            return requireNotNull(facts.compare(op, x, bound))
        }
        fun below(mirror: Boolean): Boolean {
            val threshold = if (mirror) -k else k
            fun cut(edge: Double, inclusive: Boolean): Boolean = if (mirror != negated)
                test(if (inclusive) ">=" else ">", -edge)
            else test(if (inclusive) "<=" else "<", edge)
            if (operation == "sign") return when {
                threshold <= -1.0 -> false
                threshold > 1.0 -> true
                else -> cut(0.0, threshold > 0.0)
            }
            // round(x) < n changes at n - 1/2, included only when
            // that tie rounds down (away from zero). At and beyond the
            // outer boundary of half-integers use the exact integer cut.
            val n = ceil(threshold)
            return if (n <= -FIRST_INTEGRAL_BINADE || n > FIRST_INTEGRAL_BINADE)
                cut(n, false) else cut(n - 0.5, n <= 0.0)
        }
        return when (relation) {
            "<" -> below(false)
            ">" -> below(true)
            ">=" -> !below(false)
            "<=" -> !below(true)
            "==", "!=" -> {
                val equal = when {
                    k != ceil(k) -> false
                    operation == "sign" && k == 0.0 -> test("==", 0.0)
                    else -> !below(false) && !below(true)
                }
                equal == (relation == "==")
            }
            else -> error("Expected a comparison")
        }
    }
}
