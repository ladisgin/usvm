package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SharedMotionTest {
    private fun axis(lo: Double, hi: Double, name: String = "a") = RoundedMotion(RealInput(name, RealInterval(lo, hi)))
    private fun RoundedMotion.step(op: String, k: Double) = assertNotNull(append(op, k))
    private val one = BigDecimal.ONE

    @Test
    fun sharedRoundedThicknessKeepsTheWholeContactPlateau() {
        val t = axis(0.0, 2.0).step("+", 4.0)
        val half = t.step("/", 2.0)
        val bottom = assertNotNull(RoundedMotion.combine(listOf(
            half to one, half.step("-", 1.0) to one, t.step("+", 2.0) to BigDecimal(-.5),
        )))
        val radius = Math.scalb(1.0, -51)
        for (contact in listOf(.5, 1.5)) {
            val lo = contact - radius
            val hi = contact + radius
            for (x in listOf(0.0, Math.nextDown(lo), lo, contact, hi, Math.nextUp(hi), 2.0)) {
                val expected = BigDecimal((4.0 + x) / 2.0 - 2.0)
                assertEquals(0, bottom(x).compareTo(expected))
            }
        }
    }

    @Test
    fun decreasingPrefixAndOpposingSlopesCanCancelExactly() {
        val t = assertNotNull(axis(0.0, 2.0).append("-", 6.0, constantFirst = true))
        val opposite = assertNotNull(t.append("-", 8.0, constantFirst = true))
        val sum = assertNotNull(RoundedMotion.combine(listOf(t to one, opposite to one)))
        val difference = assertNotNull(RoundedMotion.combine(listOf(t.step("*", 2.0) to one, t to -one)))
        for (x in listOf(0.0, .125, 1.2, 2.0)) {
            assertEquals(0, sum(x).compareTo(BigDecimal(8)))
            assertEquals(0, difference(x).compareTo(BigDecimal(6.0 - x)))
        }
    }

    @Test
    fun unroundedEndpointJustPastEightWouldRoundBackToEight() {
        val x = axis(4.0, 6.0)
        val shift = 2.0 + Math.ulp(4.0)
        assertEquals(8.0, 6.0 + shift)
        assertNotNull(RoundedMotion.combine(listOf(x to one, x.step("+", 2.0) to one)))
        assertNull(RoundedMotion.combine(listOf(x to one, x.step("+", shift) to one)))
    }

    @Test
    fun rejectUnrelatedInputsAndAnyInexactIntermediateOperation() {
        val x = axis(4.0, 6.0)
        val large = Math.scalb(1.0, 53)
        for (other in listOf(axis(4.0, 6.0, "b"), axis(4.0, 5.0),
            x.step("+", .1), x.step("/", 3.0), x.step("+", large).step("-", large))) {
            assertNull(RoundedMotion.combine(listOf(x to one, other to -one)))
        }
        assertNull(RoundedMotion.combine(emptyList()))
    }

    @Test
    fun exactSignChangesAcrossZeroDoNotExcuseLaterRounding() {
        val x = axis(-1.0, 1.0)
        for (op in listOf("*", "/")) for (k in listOf(-1.0, 1.0)) {
            val signed = x.step(op, k)
            val sum = assertNotNull(RoundedMotion.combine(listOf(x to one, signed to one)))
            for (v in listOf(-1.0, -Double.MIN_VALUE, -0.0, 0.0, Double.MIN_VALUE, 1.0)) {
                assertEquals(0, sum(v).compareTo(BigDecimal(v) + BigDecimal(signed.at(v))))
            }
            assertNull(RoundedMotion.combine(listOf(x to one, signed.step("+", 1.0) to one)))
            assertNull(RoundedMotion.combine(listOf(x to one, signed.step("/", 2.0) to one)))
        }
    }

    @Test
    fun crossingZeroRequiresSubnormalSpacingEvenWithNormalEndpoints() {
        val x = axis(-1.0, 1.0)
        assertNull(RoundedMotion.combine(listOf(x to one, x.step("/", 2.0) to one)))
        val tiny = axis(-Double.MIN_VALUE, Double.MIN_VALUE)
        val sum = assertNotNull(RoundedMotion.combine(listOf(tiny to one, tiny.step("*", 2.0) to one)))
        assertEquals(0, sum(Double.MIN_VALUE).compareTo(BigDecimal(3.0 * Double.MIN_VALUE)))
    }
}
