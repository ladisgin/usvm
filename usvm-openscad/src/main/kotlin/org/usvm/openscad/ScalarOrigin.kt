package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.math.ceil

/** A short chain of binary64 operations on a specific input. Unlike a
 * range hint, this must survive interning as part of the value itself. */
internal sealed interface ScalarOrigin {
    data class Doubled(val input: RealInput) : ScalarOrigin
    data class Floor(val input: RealInput) : ScalarOrigin
    data class Square(val input: RealInput) : ScalarOrigin
    data class Quotient(val input: RealInput, val step: Double) : ScalarOrigin
    data class Ceiling(val quotient: Quotient) : ScalarOrigin
    data class Multiple(val quotient: Quotient) : ScalarOrigin {
        // The quotient must be normal and finite. Scaling by a power of two
        // then loses no bits. A finite integral ceil scaled back by a normal
        // power of two is also exact (the caller already checked overflow).
        fun roundsUp(domain: RealInterval): Boolean {
            val step = quotient.step
            return step >= java.lang.Double.MIN_NORMAL && step == Math.scalb(1.0, Math.getExponent(step)) &&
                domain.lower / step > java.lang.Double.MIN_NORMAL && (domain.upper / step).isFinite()
        }

        // Probe the first number above each rounded step. At a decimal step
        // it may still divide back to the integer below it. This bounded
        // search never establishes a proof, even if no such point is found.
        fun probe(domain: RealInterval): Pair<RealInput, Double>? {
            val step = quotient.step
            var i = ceil(domain.lower / step)
            repeat(16) {
                val x = Math.nextUp(i * step)
                if (x > domain.upper) return null
                if (x >= domain.lower && ceil(x / step) * step < x) return quotient.input to x
                if (i + 1.0 == i) return null
                i++
            }
            return null
        }
    }

    // Preserve only the enclosure as an affine form. The annotation can
    // justify a separate identity, not a zero residual for a nonlinear step.
    fun enclose(bounds: RealInterval): AffineValue {
        val hi = BigDecimal(bounds.upper)
        val middle = (BigDecimal(bounds.lower) + hi).divide(BigDecimal(2))
        return AffineValue(bounds, emptyMap(), middle, hi - middle, origin = this)
    }
}

/** A single positive normal input, with literal zeroes on every other axis.
 * Restrict the square to normal, finite values. In this range sqrt(fl(x*x))
 * rounds back to x. For x = m*2^e with 1 < m < 2, the squared midpoint
 * below x is x*ulp(x) - ulp(x)^2/4 away from x*x. This exceeds the half
 * ulp error of the square in both binades (m < sqrt(2) and m >= sqrt(2)).
 * The upper midpoint is farther away. Powers of two square exactly. */
internal fun axialInput(vector: List<*>): AffineValue? {
    var axis: AffineValue? = null
    for (v in vector) {
        if (v is Number && v.toDouble() == 0.0) continue
        if (v !is AffineValue || v.input == null || axis != null) return null
        if (v.bounds.lower < Math.scalb(1.0, -511) || v.bounds.upper > Math.scalb(1.0, 511)) return null
        axis = v
    }
    return axis
}
