package org.usvm.approximation

import kotlin.math.abs

/**
 * Enclose forward trig using [terms] nonzero Maclaurin terms after quadrant reduction.
 * The range includes interior extrema and the same binary64 allowance as [IntervalRealTheory].
 */
class TaylorRealTheory(val terms: Int = DEFAULT_TERMS) : RealTheoryBackend {
    init {
        require(terms in MIN_TERMS..MAX_TERMS) { "Taylor terms must be in $MIN_TERMS..$MAX_TERMS" }
    }

    override fun enclose(function: TrigonometricFunction, unit: AngleUnit, argument: RealInterval): RealInterval {
        val degrees = if (unit == AngleUnit.DEGREES) argument else argument.toDegreeInterval()
        fun range(sine: Boolean) = degrees.periodicDegrees(sine) { endpoint(it, sine) }
        return when (function) {
            TrigonometricFunction.SIN -> range(true)
            TrigonometricFunction.COS -> range(false)
            TrigonometricFunction.TAN -> {
                degrees.checkTangentDomain()
                range(true) / range(false)
            }
        }
    }

    private fun endpoint(degrees: Double, sine: Boolean): RealInterval {
        // Both integer periods are exact. IEEE remainder reduces to the nearest quarter
        // turn with a signed residual in [-45, 45] degrees.
        val turn = StrictMath.IEEEremainder(degrees, 360.0)
        val residual = StrictMath.IEEEremainder(turn, 90.0)
        val quadrant = Math.floorMod(((turn - residual) / 90.0).toInt(), 4)
        val useSine = if (quadrant % 2 == 0) sine else !sine
        val radians = RealInterval(residual, residual) * RADIANS_PER_DEGREE
        val value = series(radians, useSine)
        return when (quadrant) {
            0 -> value
            1 -> if (sine) value else -value
            2 -> -value
            else -> if (sine) -value else value
        }
    }

    private fun series(radians: RealInterval, sine: Boolean): RealInterval {
        val square = radians * radians
        var degree = if (sine) 1 else 0
        var term = if (sine) radians else ONE
        var sum = term
        for (k in 1..terms) {
            val divisor = ((degree + 1) * (degree + 2)).toDouble()
            term = -(term * square / RealInterval(divisor, divisor))
            degree += 2
            if (k < terms) sum += term
        }
        // The coefficient between the last included and first omitted terms is zero.
        // Taylor's theorem through degree (degree-1) thus bounds the absolute error by
        // |r|^degree/degree! since all derivatives of sine and cosine have magnitude <= 1.
        val error = maxOf(abs(term.lower), abs(term.upper))
        return sum + RealInterval(-error, error)
    }

    companion object {
        const val MIN_TERMS = 1
        const val MAX_TERMS = 12
        const val DEFAULT_TERMS = 5

        private val ONE = RealInterval(1.0, 1.0)
        private val RADIANS_PER_DEGREE =
            RealInterval(Math.nextDown(Math.PI), Math.nextUp(Math.PI)) / RealInterval(180.0, 180.0)
    }
}
