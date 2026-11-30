package org.usvm.approximation

import org.junit.jupiter.api.Test
import org.usvm.approximation.AngleUnit.DEGREES
import org.usvm.approximation.AngleUnit.RADIANS
import org.usvm.approximation.TrigonometricFunction.COS
import org.usvm.approximation.TrigonometricFunction.SIN
import org.usvm.approximation.TrigonometricFunction.TAN
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TaylorRealTheoryTest {
    private fun RealInterval.encloses(value: Double) {
        assertTrue(value >= lower && value <= upper, "Expected $value in $this")
    }

    private fun point(value: Double) = RealInterval(value, value)

    @Test
    fun remainderEnclosesExactValuesAcrossOrdersAndTightensTheResult() {
        for (terms in listOf(1, 2, 3, 5, 12)) {
            val theory = TaylorRealTheory(terms)
            theory.enclose(SIN, DEGREES, point(30.0)).encloses(0.5)
            theory.enclose(COS, DEGREES, point(120.0)).encloses(-0.5)
            theory.enclose(TAN, DEGREES, point(-45.0)).encloses(-1.0)
            theory.enclose(COS, RADIANS, point(0.7)).encloses(StrictMath.cos(0.7))
            theory.enclose(SIN, RADIANS, point(-0.7)).encloses(StrictMath.sin(-0.7))
        }
        val coarse = TaylorRealTheory(1).enclose(SIN, DEGREES, point(30.0))
        val fine = TaylorRealTheory(5).enclose(SIN, DEGREES, point(30.0))
        assertTrue(fine.upper - fine.lower < (coarse.upper - coarse.lower) / 1000)
        assertFailsWith<IllegalArgumentException> { TaylorRealTheory(0) }
        assertFailsWith<IllegalArgumentException> { TaylorRealTheory(13) }
    }

    @Test
    fun interiorExtremaAndPeriodWrapAreIncluded() {
        val theory = TaylorRealTheory()
        for (turns in listOf(-5, 0, 2)) {
            val offset = 360.0 * turns
            assertEquals(1.0, theory.enclose(SIN, DEGREES, RealInterval(offset + 89.0, offset + 91.0)).upper)
            assertEquals(-1.0, theory.enclose(SIN, DEGREES, RealInterval(offset - 92.0, offset - 88.0)).lower)
            assertEquals(-1.0, theory.enclose(COS, DEGREES, RealInterval(offset + 179.0, offset + 182.0)).lower)
            assertEquals(1.0, theory.enclose(COS, DEGREES, RealInterval(offset - 0.3, offset + 0.4)).upper)
        }
        for (fn in listOf(SIN, COS)) {
            assertEquals(RealInterval(-1.0, 1.0), theory.enclose(fn, DEGREES, RealInterval(-130.5, 230.0)))
        }
        theory.enclose(SIN, DEGREES, point(-1e-15)).encloses(0.0) // Native degree reduction can round to zero.
    }

    @Test
    fun tangentRefinesAtPolesAndEnclosesBothSides() {
        val theory = TaylorRealTheory()
        for (pole in listOf(-270.0, -90.0, 90.0, 270.0)) {
            for (bounds in listOf(point(pole), RealInterval(pole, pole + 1.0), RealInterval(pole - 1.0, pole + 1.0))) {
                assertFailsWith<ArithmeticException> { theory.enclose(TAN, DEGREES, bounds) }
            }
        }
        assertFailsWith<ArithmeticException> { theory.enclose(TAN, RADIANS, RealInterval(1.5, 1.6)) }
        for (angle in listOf(89.98, 90.02)) {
            val bounds = RealInterval(angle - 0.01, angle + 0.01)
            val result = theory.enclose(TAN, DEGREES, bounds)
            result.encloses(StrictMath.tan(Math.toRadians(angle)))
            assertTrue(if (angle < 90.0) result.lower > 0 else result.upper < 0)
        }
    }

    @Test
    fun independentDegreeReferencesStayInsideAcrossLargeWholeTurns() {
        val rng = Random(42)
        val theory = TaylorRealTheory(7)
        // Dyadic endpoints and sample positions survive addition of these exact integer periods.
        for (turns in listOf(-100_000_000, -1, 0, 1, 100_000_000)) {
            val shift = 360.0 * turns
            repeat(32) {
                val start = rng.nextInt(-1440, 1441) / 4.0
                val width = rng.nextInt(1, 181) / 4.0
                val domain = RealInterval(shift + start, shift + start + width)
                val sine = theory.enclose(SIN, DEGREES, domain)
                val cosine = theory.enclose(COS, DEGREES, domain)
                for (i in 0..8) {
                    val radians = Math.toRadians(start + width * i / 8)
                    sine.encloses(StrictMath.sin(radians))
                    cosine.encloses(StrictMath.cos(radians))
                }
            }
        }
    }

    @Test
    fun checkedTheorySubmitsTheSelectedSeriesEnclosure() {
        val series = TaylorRealTheory(1)
        val domain = RealInterval(29.0, 31.0)
        val expected = series.enclose(SIN, DEGREES, domain)
        val checkedQueries = mutableListOf<TrigRangeQuery>()
        val checked = SolverCheckedRealTheory(TrigRangeOracle {
            checkedQueries.add(it)
            TheoryAnswer.UNSAT
        }, series)
        assertEquals(expected, checked.enclose(SIN, DEGREES, domain))
        assertEquals(listOf(TrigRangeQuery(SIN, DEGREES, domain, expected)), checkedQueries)
    }
}
