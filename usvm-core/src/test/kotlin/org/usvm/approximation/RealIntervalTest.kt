package org.usvm.approximation

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RealIntervalTest {
    private fun RealInterval.encloses(value: Double) =
        assertTrue(value >= lower && value <= upper, "Expected $value in $this")

    @Test
    fun exactZeroProductsKeepTheirSignsAndNonzeroUnderflowIsEnclosed() {
        val zero = RealInterval(0.0, 0.0)
        val whole = RealInterval(-Double.MAX_VALUE, Double.MAX_VALUE)
        assertEquals(RealInterval(-0.0, 0.0), zero * whole)
        assertEquals(RealInterval(-0.0, 0.0), whole * zero)
        assertEquals(RealInterval(-0.0, -0.0), zero * RealInterval(-4.0, -1.0))
        val tiny = RealInterval(Double.MIN_VALUE, Double.MIN_VALUE)
        assertTrue((tiny * tiny).upper > 0.0)
    }

    @Test
    fun sumsOfZeroIntervalsKeepThePossibleIeeeSigns() {
        val positive = RealInterval(0.0, 0.0)
        val negative = RealInterval(-0.0, -0.0)
        val either = RealInterval(-0.0, 0.0)
        assertEquals(negative, negative + negative)
        assertEquals(positive, either + positive)
        assertEquals(either, negative + RealInterval(0.0, -0.0))
        assertEquals(positive, negative - negative)
        assertEquals(negative, negative - positive)
        assertEquals(either, either - positive)
        val tiny = RealInterval(Double.MIN_VALUE, Double.MIN_VALUE)
        val nonzeroOperands = tiny - tiny
        assertTrue(nonzeroOperands.lower < 0.0 && nonzeroOperands.upper > 0.0)
    }

    @Test
    fun squareRootBoundsRoundOutwardAndPreserveExactSquares() {
        assertEquals(RealInterval(0.0, 2.0), RealInterval(0.0, 4.0).sqrt())
        assertEquals(RealInterval(1.5, 3.0), RealInterval(2.25, 9.0).sqrt())
        assertEquals((-0.0).toRawBits(), RealInterval(-0.0, 0.0).sqrt().lower.toRawBits())
        for (x in listOf(Double.MIN_VALUE, Math.nextUp(Double.MIN_VALUE), 2.0, 3.0, Double.MAX_VALUE)) {
            val bounds = RealInterval(x, x).sqrt()
            assertTrue(BigDecimal(bounds.lower).pow(2) <= BigDecimal(x))
            assertTrue(BigDecimal(bounds.upper).pow(2) >= BigDecimal(x))
            assertTrue(bounds.upper <= Math.nextUp(bounds.lower))
        }
        assertFailsWith<ArithmeticException> { RealInterval(-1.0, 4.0).sqrt() }
    }

    @Test
    fun includesInteriorExtremaAndNarrowsAwayFromThem() {
        val upperPeak = RealInterval(88.0, 94.0).sinDegrees()
        assertEquals(1.0, upperPeak.upper)
        assertTrue(upperPeak.lower > 0.99)
        assertEquals(-1.0, RealInterval(-91.0, -89.0).sinDegrees().lower)
        assertEquals(-1.0, RealInterval(179.0, 181.0).cosDegrees().lower)
        assertEquals(1.0, RealInterval(-0.00001, 0.00001).cosDegrees().upper)
        assertEquals(RealInterval(-1.0, 1.0), RealInterval(-360.0, 720.0).sinDegrees())

        val tinyNegative = RealInterval(-1e-15, -1e-15).sinDegrees()
        tinyNegative.encloses(StrictMath.sin(StrictMath.toRadians(-1e-15)))
        tinyNegative.encloses(0.0) // Degree reduction via 360 + x may round to 360.
        RealInterval(StrictMath.PI / 2, StrictMath.PI / 2).sinRadians().encloses(1.0)
    }

    @Test
    fun samplesStayInTheirEnclosuresAfterManyPeriods() {
        for (turns in listOf(-100_000_000, -3, 0, 7, 100_000_000)) {
            val base = 360.0 * turns + 19.0
            val range = RealInterval(base, base + 37.0)
            val sine = range.sinDegrees()
            val cosine = range.cosDegrees()
            val tangent = range.tanDegrees()
            for (i in 0..148) {
                val radians = StrictMath.toRadians(19.0 + i * 0.25)
                sine.encloses(StrictMath.sin(radians))
                cosine.encloses(StrictMath.cos(radians))
                tangent.encloses(StrictMath.tan(radians))
            }
        }
    }

    @Test
    fun polesAndUnrepresentableValuesDoNotProduceFiniteAnswers() {
        for (pole in listOf(-270.0, -90.0, 90.0, 270.0)) {
            assertFailsWith<ArithmeticException> { RealInterval(pole, pole).tanDegrees() }
            assertFailsWith<ArithmeticException> { RealInterval(pole - 1, pole + 1).tanDegrees() }
        }
        assertFailsWith<ArithmeticException> { RealInterval(1e20, 1e20).sinDegrees() }
        assertFailsWith<ArithmeticException> { RealInterval(-1.01, 0.0).acosDegrees() }
        assertFailsWith<ArithmeticException> { RealInterval(0.0, 1.1).asinDegrees() }
        assertFailsWith<ArithmeticException> { RealInterval(1.0, 2.0) / RealInterval(-0.0, 0.5) }
        assertFailsWith<ArithmeticException> { RealInterval(2.0, 2.0) * RealInterval(0.0, Double.MAX_VALUE) }
    }

    @Test
    fun inverseRangesContainBoundaryValuesAndRestoredIntegralDegrees() {
        val args = RealInterval(-0.5, 0.5)
        args.acosDegrees().encloses(60.0)
        args.acosDegrees().encloses(120.0)
        args.asinDegrees().encloses(-30.0)
        args.asinDegrees().encloses(30.0)
        RealInterval(1.0, 1.0).atanDegrees().encloses(45.0)
        val atPole = RealInterval(-1.0, -1.0).asinDegrees()
        assertEquals(-90.0, atPole.lower)
        assertTrue(atPole.upper < -89.999999)
    }

    @Test
    fun atan2HandlesQuadrantsBranchCutAndOrigin() {
        val positiveY = RealInterval(1.0, 2.0)
        val angle = positiveY.atan2Degrees(RealInterval(-1.0, 1.0))
        angle.encloses(45.0)
        angle.encloses(135.0)
        assertTrue(angle.lower > 44.9 && angle.upper < 135.1)
        val crossesAxis = RealInterval(-1.0, 1.0)
        assertEquals(RealInterval(-180.0, 180.0), crossesAxis.atan2Degrees(RealInterval(-3.0, -2.0)))
        assertFailsWith<ArithmeticException> { crossesAxis.atan2Degrees(RealInterval(0.0, 2.0)) }
    }

    @Test
    fun arithmeticEnclosesAllCornersAndUnderflow() {
        val x = RealInterval(-2.0, 3.0)
        val y = RealInterval(2.0, 5.0)
        assertEquals(RealInterval(-3.0, 2.0), -x)
        (x + y).encloses(8.0)
        (x - y).encloses(-7.0)
        (x * y).encloses(-10.0)
        (x * y).encloses(15.0)
        (x / y).encloses(-1.0)
        (x / y).encloses(1.5)
        val underflow = RealInterval(Double.MIN_VALUE, Double.MIN_VALUE) * RealInterval(0.5, 0.5)
        assertTrue(underflow.lower <= 0 && underflow.upper >= Double.MIN_VALUE)
    }
}
