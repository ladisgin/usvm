package org.usvm.approximation

enum class AngleUnit { DEGREES, RADIANS }
enum class TrigonometricFunction { SIN, COS, TAN }

/**
 * A replacement backend must enclose all values on the closed argument interval, including
 * the numerical error required by its client. Report an unsupported operation if the theory
 * cannot provide that guarantee. An interval crossing a singularity may request subdivision
 * by throwing ArithmeticException.
 */
fun interface RealTheoryBackend {
    fun enclose(function: TrigonometricFunction, unit: AngleUnit, argument: RealInterval): RealInterval
}

object IntervalRealTheory : RealTheoryBackend {
    override fun enclose(function: TrigonometricFunction, unit: AngleUnit, argument: RealInterval): RealInterval =
        when (function) {
            TrigonometricFunction.SIN -> if (unit == AngleUnit.DEGREES) argument.sinDegrees() else argument.sinRadians()
            TrigonometricFunction.COS -> if (unit == AngleUnit.DEGREES) argument.cosDegrees() else argument.cosRadians()
            TrigonometricFunction.TAN -> if (unit == AngleUnit.DEGREES) argument.tanDegrees() else argument.tanRadians()
        }
}

/** Does an argument in this interval have an ideal real function value outside the enclosure? */
data class TrigRangeQuery(
    val function: TrigonometricFunction,
    val unit: AngleUnit,
    val argument: RealInterval,
    val enclosure: RealInterval,
)

enum class TheoryAnswer { SAT, UNSAT, DELTA_SAT, UNKNOWN }

fun interface TrigRangeOracle {
    fun check(query: TrigRangeQuery): TheoryAnswer
}

/**
 * Require an independent real-arithmetic solver check for each requested forward-trig enclosure.
 * Only UNSAT discharges the existential query. The base enclosure retains the frontend's
 * floating-point error allowance. A solver model of ideal arithmetic is never a program witness.
 */
class SolverCheckedRealTheory(
    private val oracle: TrigRangeOracle,
    private val base: RealTheoryBackend = IntervalRealTheory,
) : RealTheoryBackend {
    override fun enclose(function: TrigonometricFunction, unit: AngleUnit, argument: RealInterval): RealInterval {
        val enclosure = base.enclose(function, unit, argument)
        val answer = oracle.check(TrigRangeQuery(function, unit, argument, enclosure))
        if (answer != TheoryAnswer.UNSAT) {
            throw UnsupportedOperationException("External real theory did not certify the $function enclosure ($answer)")
        }
        return enclosure
    }
}
