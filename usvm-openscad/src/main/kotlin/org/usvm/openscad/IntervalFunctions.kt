package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs
import kotlin.math.truncate

/** Endpoint enclosures for a binary64 libm profile. StrictMath.{exp,log,pow} are
 * within one ulp of the exact result. Allow another ulp for the frontend's libm
 * and additional neighbours across a binade boundary. Refine at poles and
 * overflow instead of interpreting NaN or infinity as an interval endpoint. */
internal object IntervalFunctions {
    private fun padded(lower: Double, upper: Double): RealInterval {
        var lo = lower
        var hi = upper
        repeat(8) {
            lo = Math.nextDown(lo)
            hi = Math.nextUp(hi)
        }
        if (!lo.isFinite() || !hi.isFinite()) throw IntervalRefinement("Transcendental result outside finite range")
        return RealInterval(lo, hi)
    }

    fun exponential(x: RealInterval): RealInterval {
        val span = padded(StrictMath.exp(x.lower), StrictMath.exp(x.upper))
        return RealInterval(if (x.lower == 0.0) 1.0 else maxOf(0.0, span.lower),
            if (x.upper == 0.0) 1.0 else span.upper)
    }

    fun logarithm(x: RealInterval): RealInterval {
        if (x.lower <= 0.0) throw IntervalRefinement("Logarithm requires positive input")
        val span = padded(StrictMath.log(x.lower), StrictMath.log(x.upper))
        return RealInterval(if (x.lower == 1.0) 0.0 else span.lower, if (x.upper == 1.0) 0.0 else span.upper)
    }

    // Both OpenSCAD log overloads divide two natural logarithms. Avoid
    // widening an exact numerator zero into a possible sign change.
    fun logarithm(base: RealInterval, x: RealInterval): RealInterval {
        val numerator = logarithm(x)
        val denominator = logarithm(base)
        val quotient = numerator / denominator
        return when {
            denominator.lower > 0 -> RealInterval(
                if (x.lower == 1.0) 0.0 else quotient.lower,
                if (x.upper == 1.0) 0.0 else quotient.upper,
            )
            else -> RealInterval(
                if (x.upper == 1.0) -0.0 else quotient.lower,
                if (x.lower == 1.0) -0.0 else quotient.upper,
            )
        }
    }

    fun power(x: RealInterval, y: RealInterval): RealInterval {
        val fixed = y.lower == y.upper
        if (fixed && y.lower == 0.0 || x.lower == 1.0 && x.upper == 1.0) return RealInterval(1.0, 1.0)
        val includesZero = x.lower <= 0.0 && x.upper >= 0.0
        if (includesZero && y.lower < 0.0) throw IntervalRefinement("Negative power at zero")
        if (x.lower < 0.0 && (!fixed || y.lower != truncate(y.lower))) {
            throw IntervalRefinement("Negative base requires a fixed integer exponent")
        }
        // On positive bases the extrema of y*ln(x) are at corners.
        // With negative bases the exponent is fixed; check zero as well
        // for a positive even power on an interval straddling zero.
        val corners = doubleArrayOf(
            StrictMath.pow(x.lower, y.lower), StrictMath.pow(x.lower, y.upper),
            StrictMath.pow(x.upper, y.lower), StrictMath.pow(x.upper, y.upper),
        )
        val lo = if (includesZero) minOf(0.0, corners.min()) else corners.min()
        val span = padded(lo, corners.max())
        val nonnegative = x.lower >= 0.0 || y.lower % 2.0 == 0.0
        return if (nonnegative) RealInterval(maxOf(0.0, span.lower), span.upper) else span
    }

    fun remainder(x: RealInterval, y: RealInterval): RealInterval {
        if (y.lower <= 0.0 && y.upper >= 0.0) throw IntervalRefinement("Remainder divisor may be zero")
        // fmod has the dividend's sign, magnitude at most |x| and strictly
        // below |y|. A fixed quotient of zero leaves the dividend unchanged.
        if (maxOf(abs(x.lower), abs(x.upper)) < minOf(abs(y.lower), abs(y.upper))) return x
        // fmod returns a binary64 value, so strictness survives as a closed
        // bound one representable number below the largest divisor magnitude.
        val limit = Math.nextDown(maxOf(abs(y.lower), abs(y.upper)))
        val lo = if (x.lower > 0.0) 0.0 else maxOf(-limit, minOf(x.lower, -0.0))
        val hi = if (x.upper < 0.0) -0.0 else minOf(limit, maxOf(x.upper, 0.0))
        return RealInterval(lo, hi)
    }
}
