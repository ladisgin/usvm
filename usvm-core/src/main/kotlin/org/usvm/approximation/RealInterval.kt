package org.usvm.approximation

import java.math.BigDecimal
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * A closed enclosure of finite real numbers with binary64 endpoints. Arithmetic rounds outwards.
 * An operation throws [ArithmeticException] if a finite enclosure cannot be produced or part of
 * the input is outside the supported domain. A caller can subdivide the box and retry.
 */
data class RealInterval(val lower: Double, val upper: Double) {
    init {
        require(lower.isFinite() && upper.isFinite() && lower <= upper) { "Expected ordered finite endpoints" }
    }

    operator fun unaryMinus() = RealInterval(-upper, -lower)

    operator fun plus(other: RealInterval) = addBounds(other.lower, other.upper)

    operator fun minus(other: RealInterval) = addBounds(-other.upper, -other.lower)

    private fun addBounds(lo: Double, hi: Double): RealInterval {
        // IEEE addition of signed zeros is exact. Minus uses the negated
        // right operand. Account for either ordering of equal zero endpoints.
        if (lower == 0.0 && upper == 0.0 && lo == 0.0 && hi == 0.0) {
            return RealInterval(minOf(lower, upper) + minOf(lo, hi), maxOf(lower, upper) + maxOf(lo, hi))
        }
        return outwards(lower + lo, upper + hi)
    }

    operator fun times(other: RealInterval): RealInterval {
        val a = lower * other.lower
        val b = lower * other.upper
        val c = upper * other.lower
        val d = upper * other.upper
        val lo = minOf(a, b, c, d)
        val hi = maxOf(a, b, c, d)
        // A zero factor is exact for every finite operand. Keep both signs of
        // zero when applicable. Nonzero factors can underflow and still need padding.
        if ((lower == 0.0 && upper == 0.0) || (other.lower == 0.0 && other.upper == 0.0)) {
            return RealInterval(lo, hi)
        }
        return outwards(lo, hi)
    }

    operator fun div(other: RealInterval): RealInterval {
        if (other.lower <= 0 && other.upper >= 0) throw ArithmeticException("Divisor may be zero")
        val a = lower / other.lower
        val b = lower / other.upper
        val c = upper / other.lower
        val d = upper / other.upper
        return outwards(minOf(a, b, c, d), maxOf(a, b, c, d))
    }

    fun sqrt(): RealInterval {
        if (lower < 0.0) throw ArithmeticException("Square root interval contains negative values")
        val lo = StrictMath.sqrt(lower)
        val hi = StrictMath.sqrt(upper)
        // sqrt is correctly rounded. Squaring its binary64 result exactly tells us
        // when the directed bound needs the adjacent double, even for subnormals.
        fun square(value: Double) = BigDecimal(value).pow(2)
        return RealInterval(
            if (square(lo) > BigDecimal(lower)) Math.nextDown(lo) else lo,
            if (square(hi) < BigDecimal(upper)) Math.nextUp(hi) else hi,
        )
    }

    fun sinDegrees(): RealInterval = periodic(sine = true)

    fun cosDegrees(): RealInterval = periodic(sine = false)

    fun tanDegrees(): RealInterval {
        checkTangentDomain()
        // Near a pole, the denominator enclosure may still contain zero even when the exact
        // interval does not. In that case the caller must subdivide or report uncertainty.
        return sinDegrees() / cosDegrees()
    }

    fun sinRadians(): RealInterval = toDegreeInterval().sinDegrees()
    fun cosRadians(): RealInterval = toDegreeInterval().cosDegrees()
    fun tanRadians(): RealInterval = toDegreeInterval().tanDegrees()

    fun asinDegrees(): RealInterval {
        checkUnitDomain()
        return inverseBounds(StrictMath.asin(lower), StrictMath.asin(upper), -90.0, 90.0)
    }

    fun acosDegrees(): RealInterval {
        checkUnitDomain()
        return inverseBounds(StrictMath.acos(upper), StrictMath.acos(lower), 0.0, 180.0)
    }

    fun atanDegrees(): RealInterval =
        inverseBounds(StrictMath.atan(lower), StrictMath.atan(upper), -90.0, 90.0)

    /** The receiver is y and [x] is the second argument of atan2(y, x). */
    fun atan2Degrees(x: RealInterval): RealInterval {
        if (lower <= 0.0 && upper >= 0.0) {
            if (x.lower <= 0.0 && x.upper >= 0.0) throw ArithmeticException("atan2 box contains the origin")
            if (x.upper < 0.0) return RealInterval(-180.0, 180.0) // Enclose both sides of the branch cut.
        }
        // Off the cut, atan2 is continuous and monotone along each edge of the rectangle.
        val a = StrictMath.atan2(lower, x.lower)
        val b = StrictMath.atan2(lower, x.upper)
        val c = StrictMath.atan2(upper, x.lower)
        val d = StrictMath.atan2(upper, x.upper)
        return inverseBounds(minOf(a, b, c, d), maxOf(a, b, c, d), -180.0, 180.0)
    }

    private fun checkUnitDomain() {
        if (lower < -1 || upper > 1) throw ArithmeticException("Inverse trigonometric argument outside [-1,1]")
    }

    private fun checkAngles() {
        if (lower < -MAX_DEGREES || upper > MAX_DEGREES) throw ArithmeticException("Angle outside reduction range")
    }

    internal fun checkTangentDomain() {
        checkAngles()
        if (containsPhase(90, 180)) throw ArithmeticException("Tangent interval contains a pole")
    }

    internal fun toDegreeInterval(): RealInterval = this * DEGREES_PER_RADIAN

    private fun periodic(sine: Boolean): RealInterval = periodicDegrees(sine) { degrees ->
        // The IEEE remainder of a binary64 value by the exact integer period is exact.
        val radians = StrictMath.toRadians(StrictMath.IEEEremainder(degrees, 360.0))
        val value = if (sine) StrictMath.sin(radians) else StrictMath.cos(radians)
        RealInterval(value, value)
    }

    /** Combine estimates of the endpoints with the exact interior extrema and the shared
     * allowance for binary64 trigonometric evaluation in the frontend. */
    internal fun periodicDegrees(sine: Boolean, endpoint: (Double) -> RealInterval): RealInterval {
        checkAngles()
        if (upper - lower >= 360.0) return UNIT_RANGE

        val left = endpoint(lower)
        val right = endpoint(upper)
        val min = if (containsPhase(if (sine) -90 else 180, 360)) -1.0
                  else maxOf(-1.0, Math.nextDown(minOf(left.lower, right.lower) - TRIG_ERROR))
        val max = if (containsPhase(if (sine) 90 else 0, 360)) 1.0
                  else minOf(1.0, Math.nextUp(maxOf(left.upper, right.upper) + TRIG_ERROR))
        return RealInterval(min, max)
    }

    private fun containsPhase(phase: Int, period: Int): Boolean {
        if (upper - lower >= period) return true
        // A rounded quotient can sit on the wrong side of an integer. Check its neighbours.
        // Under MAX_DEGREES these integer multiples and the extrema are exactly representable.
        val turn = floor(lower / period).toLong()
        for (k in turn - 1..turn + 2) {
            val point = (k * period + phase).toDouble()
            if (point >= lower && point <= upper) return true
        }
        return false
    }

    companion object {
        private const val MAX_DEGREES = 68_719_476_736.0 // 2^36, period products are exact integers.
        private val UNIT_RANGE = RealInterval(-1.0, 1.0)

        /**
         * Absolute frontend error allowance for degree sine and cosine. Reducing x - k*360
         * and subtracting up to three quadrants costs at most ulp(360) degrees per subtraction.
         * Conversion costs < 3 ulp(pi), sin/cos are 1-Lipschitz and StrictMath endpoint error
         * is <= 1 ulp. 64 ulp(1) covers their sum and the IEEEremainder reduction.
         */
        val TRIG_ERROR = 64.0 * Math.ulp(1.0)

        private val DEGREES_PER_RADIAN = outwards(
            180.0 / Math.nextUp(Math.PI), 180.0 / Math.nextDown(Math.PI)
        )

        private fun outwards(lo: Double, hi: Double): RealInterval {
            val a = Math.nextDown(lo)
            val b = Math.nextUp(hi)
            if (!a.isFinite() || !b.isFinite()) throw ArithmeticException("Interval exceeds finite binary64 range")
            return RealInterval(a, b)
        }

        private fun inverseBounds(lo: Double, hi: Double, min: Double, max: Double): RealInterval {
            val degrees = RealInterval(lo, hi) * DEGREES_PER_RADIAN
            // StrictMath specifies an error of one ulp in radians. Clients may also restore
            // an integral degree when its forward function reproduces the input. Away from
            // the exact extremum, the smallest sin/cos slope at a neighbouring integral
            // degree has magnitude sin(1 degree) in radians. This bounds that correction by
            // < 1e-9 degree, including the forward enclosure's absolute error.
            val pad = 1e-9
            val lower = Math.nextDown(degrees.lower - 4 * Math.ulp(180.0))
            val upper = Math.nextUp(degrees.upper + 4 * Math.ulp(180.0))
            val nextLowerInteger = floor(lower)
            val nextUpperInteger = ceil(upper)
            val a = if (lower - nextLowerInteger <= pad) nextLowerInteger else lower
            val b = if (nextUpperInteger - upper <= pad) nextUpperInteger else upper
            return RealInterval(maxOf(min, a), minOf(max, b))
        }
    }
}
