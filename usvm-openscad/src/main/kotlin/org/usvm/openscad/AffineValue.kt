package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.math.abs

/** Exact dyadic coefficients and a bound on accumulated binary64 rounding error. */
internal data class RealInput(val name: String, val domain: RealInterval)
internal data class AffineValue(
    val bounds: RealInterval,
    val coefficients: Map<RealInput, BigDecimal>,
    val offset: BigDecimal,
    val error: BigDecimal,
    val input: RealInput? = null,
    // The concrete value is the binary64 rounding of the exact linear form.
    private val roundedOnce: Boolean = false,
    // Part of the diagram leaf's identity. Equal ranges can belong to
    // unrelated inputs, or to different computations on one input.
    val origin: ScalarOrigin? = null,
) {
    companion object {
        fun input(name: String, bounds: RealInterval): AffineValue {
            val symbol = RealInput(name, bounds)
            return AffineValue(bounds, mapOf(symbol to BigDecimal.ONE), BigDecimal.ZERO, BigDecimal.ZERO, symbol)
        }

        fun of(value: Any?): AffineValue? = when (value) {
            is AffineValue -> value
            is Number -> value.toDouble().takeIf(Double::isFinite)?.let {
                AffineValue(RealInterval(it, it), emptyMap(), BigDecimal(it), BigDecimal.ZERO)
            }
            else -> null
        }
    }

    private fun combine(other: AffineValue, subtract: Boolean): Map<RealInput, BigDecimal> {
        val result = coefficients.toMutableMap()
        for ((key, coefficient) in other.coefficients) {
            val current = result[key] ?: BigDecimal.ZERO
            val sum = if (subtract) current - coefficient else current + coefficient
            if (sum.signum() == 0) result.remove(key) else result[key] = sum
        }
        return result
    }

    fun subtractForm(other: AffineValue): AffineValue = copy(coefficients = combine(other, true),
        offset = offset - other.offset, error = error + other.error, input = null, roundedOnce = false, origin = null)

    fun sameRoundedValue(other: AffineValue): Boolean =
        roundedOnce && other.roundedOnce && coefficients == other.coefficients && offset.compareTo(other.offset) == 0

    // A finite, once-rounded difference of two binary64 inputs has their
    // order sign: distinct inputs differ by at least the smallest subnormal.
    // Earlier rounding, non-unit coefficients or an offset invalidate this rule.
    fun differenceInputs(): Pair<RealInput, RealInput>? {
        if (!roundedOnce || offset.signum() != 0 || coefficients.size != 2) return null
        val x = coefficients.entries.firstOrNull { it.value.compareTo(BigDecimal.ONE) == 0 } ?: return null
        val y = coefficients.entries.firstOrNull { it.value.compareTo(-BigDecimal.ONE) == 0 } ?: return null
        return x.key to y.key
    }

    fun linear(op: String, other: AffineValue, interval: RealInterval, facts: OrderFacts): Any {
        val form = when (op) {
            "+" -> copy(coefficients = combine(other, false), offset = offset + other.offset, error = error + other.error)
            "-" -> subtractForm(other)
            "*" -> when {
                other.coefficients.isEmpty() && other.error.signum() == 0 -> scaled(other.offset)
                coefficients.isEmpty() && error.signum() == 0 -> other.scaled(offset)
                else -> return interval
            }
            "/" -> {
                if (other.coefficients.isNotEmpty() || other.error.signum() != 0 || other.offset.signum() == 0) return interval
                val reciprocal = 1.0 / other.offset.toDouble()
                if (!reciprocal.isFinite()) return interval
                val q = BigDecimal(reciprocal)
                val product = scaled(q)
                // x/c - x*q = (x/c)*(1-c*q). The interval can enclose only
                // the rounded quotient. Allow an ulp for the exact magnitude,
                // even when both endpoints have underflowed to zero.
                val residual = (BigDecimal.ONE - other.offset * q).abs()
                val magnitude = maxOf(abs(interval.lower), abs(interval.upper))
                val maxQuotient = BigDecimal(magnitude) + BigDecimal(Math.ulp(magnitude))
                product.copy(error = product.error + maxQuotient * residual)
            }
            else -> return interval
        }
        // One full ulp of the outward result bounds each operation's native rounding,
        // including subnormals. Cap symbolic storage and fall back to the interval.
        val roundoff = BigDecimal(Math.ulp(maxOf(abs(interval.lower), abs(interval.upper))))
        val rounded = form.copy(bounds = interval, error = form.error + roundoff, input = null,
            roundedOnce = form.error.signum() == 0, origin = null)
        if (rounded.coefficients.size > 32 || (rounded.coefficients.values + rounded.offset + rounded.error).any {
                it.precision() > 2048 || abs(it.scale()) > 2048
            }) return interval
        return rounded.copy(bounds = rounded.enclose(facts, interval))
    }

    private fun scaled(factor: BigDecimal): AffineValue = copy(
        coefficients = coefficients.mapValues { (_, coefficient) -> coefficient * factor },
        offset = offset * factor, error = error * factor.abs(), input = null, origin = null,
    )

    fun negated(): AffineValue = scaled(-BigDecimal.ONE).copy(bounds = -bounds, input = null)

    fun enclose(facts: OrderFacts, interval: RealInterval): RealInterval {
        val (lo, hi) = exactRange(facts)
        fun down(exact: BigDecimal): Double {
            val value = exact.toDouble()
            return if (value.isFinite() && BigDecimal(value) > exact) Math.nextDown(value) else value
        }
        fun up(exact: BigDecimal): Double = -down(-exact)
        return RealInterval(maxOf(interval.lower, down(lo)), minOf(interval.upper, up(hi)))
    }

    fun exactRange(facts: OrderFacts): Pair<BigDecimal, BigDecimal> {
        var lo = offset - error
        var hi = offset + error
        for ((key, coefficient) in coefficients) {
            val domain = facts.domain(key)
            val a = BigDecimal(domain.lower) * coefficient
            val b = BigDecimal(domain.upper) * coefficient
            lo += minOf(a, b)
            hi += maxOf(a, b)
        }
        return lo to hi
    }
}

internal fun intervalBoundsOrNull(value: Any?): RealInterval? = when (value) {
    is RealInterval -> value
    is AffineValue -> value.bounds
    is IntervalExtremum -> value.bounds
    else -> null
}
