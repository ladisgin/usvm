package org.usvm.openscad

import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RoundedMotionTest {
    private fun op(name: String, vararg args: Any?) =
        intervalOperation(name, args.toList(), IntervalRealTheory, OrderFacts())

    private fun motion(value: Any?) = assertNotNull(assertIs<AffineValue>(value).motion)

    @Test
    fun lipPositionRoundsEveryInstructionInOrder() {
        val h = AffineValue.input("h", RealInterval(1.0, 1.2))
        val lip = op("-", op("*", 7, h), 1.2)
        val shift = motion(op("-", op("max", 5.7, lip), .1))
        assertEquals(h.input, shift.input)
        val lo = 1.057142857142857
        val contact = 1.0857142857142856
        assertEquals(Math.nextDown(6.1), shift.at(lo))
        assertEquals(Math.nextUp(6.1), shift.at(Math.nextUp(lo)))
        assertEquals(6.3 - 2 * Math.ulp(6.3), shift.at(Math.nextDown(contact)))
        assertEquals(6.3, shift.at(contact))
        assertEquals(6.3 + 2 * Math.ulp(6.3), shift.at(Math.nextUp(contact)))
        // Neither branch of this max applies across the entire domain.
        assertIs<RealInterval>(op("max", 6.0, lip))
    }

    @Test
    fun reverseOrderAndDivisionUseActualScalarOperations() {
        val x = AffineValue.input("x", RealInterval(2.0, 4.0))
        val difference = motion(op("-", 5, op("/", x, 10)))
        val negative = motion(op("-", op("/", x, 10)))
        assertEquals(4.8, difference.at(2.0))
        assertEquals(4.6, difference.at(4.0))
        assertEquals(-.3, negative.at(3.0))
        assertNotEquals(negative.at(3.0), motion(op("*", x, -.1)).at(3.0))
        assertEquals(-.3, motion(op("/", x, -10)).at(3.0))
    }

    @Test
    fun cancellationPreservesTheFirstRoundingAndLeafIdentity() {
        val x = AffineValue.input("x", RealInterval(1.0, 4.0))
        val large = Math.scalb(1.0, 53)
        val a = op("-", op("+", large, x), large)
        val b = op("-", op("+", large, x), large)
        assertEquals(a, b)
        assertEquals(0.0, motion(a).at(1.0))
        assertEquals(4.0, motion(a).at(3.0))
        assertNotEquals(motion(x), motion(a))
        assertNotEquals(x, x.copy(motion = motion(a)))
    }

    @Test
    fun derivedEnclosuresAndPotentiallyFusedProductsHaveNoHistory() {
        val x = AffineValue.input("x", RealInterval(1.0, 2.0))
        val y = AffineValue.input("y", x.bounds)
        val dot = op("*", listOf(-1.0, x), listOf(1.0, 1.0 - Math.scalb(1.0, -27)))
        for (value in listOf(op("+", x, y), op("-", x, y), op("sin", x), dot, x.subtractForm(y),
            x.linear("+", requireNotNull(AffineValue.of(1)), RealInterval(2.0, 3.0), OrderFacts()))) {
            assertNull(assertIs<AffineValue>(value).motion)
        }
    }

    @Test
    fun lengthAndFinitenessChecksApplyToTheOriginalDomain() {
        val x = AffineValue.input("x", RealInterval(1.0, 2.0))
        var result = x
        repeat(16) { result = assertIs<AffineValue>(op("+", result, 1.0)) }
        assertEquals(18.0, motion(result).at(2.0))
        val dropped = assertIs<AffineValue>(op("+", result, 1.0))
        assertNull(dropped.motion)
        assertNull(assertIs<AffineValue>(op("-", dropped)).motion)
        assertNull(motion(x).append("*", Double.MAX_VALUE))
        assertNull(motion(x).append("/", 0.0))
        assertNull(motion(x).append("/", 2.0, constantFirst = true))
        assertNull(motion(x).append("+", Double.POSITIVE_INFINITY))
    }
}
