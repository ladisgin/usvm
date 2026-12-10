package org.usvm.openscad

import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IntervalMatrixTest {
    private val x = AffineValue.input("x", RealInterval(2.0, 3.0))
    private fun op(name: String, vararg args: Any?) =
        intervalOperation(name, args.toList(), IntervalRealTheory, OrderFacts())

    private fun check(value: Any?, low: Double, high: Double) {
        val bounds = intervalBoundsOrNull(value) ?: (value as Number).toDouble().let { RealInterval(it, it) }
        assertTrue(bounds.lower <= low && bounds.upper >= high, "$bounds should enclose [$low,$high]")
        assertEquals(low, bounds.lower, 1e-12)
        assertEquals(high, bounds.upper, 1e-12)
    }

    @Test
    fun rectangularProductsKeepTheirNativeResultShapes() {
        val row = listOf(x, 4)
        val matrix = listOf(row, listOf(-1, x))
        check(op("*", row, listOf(2, -1)), 0.0, 2.0)
        val mv = op("*", matrix, listOf(2, -1)) as List<*>
        check(mv[0], 0.0, 2.0)
        check(mv[1], -5.0, -4.0)
        val right = listOf(listOf(2, 1, 0), listOf(-1, 0, 3))
        val vm = op("*", row, right) as List<*>
        val mm = op("*", matrix, right) as List<*>
        assertEquals(vm, mm[0])
        assertEquals(3, vm.size)
        check(vm[0], 0.0, 2.0)
        check(vm[1], 2.0, 3.0)
        check(vm[2], 12.0, 12.0)
        val last = mm[1] as List<*>
        check(last[0], -5.0, -4.0)
        check(last[1], -1.0, -1.0)
        check(last[2], 6.0, 9.0)
        val neg = op("-", listOf(row, listOf(true))) as List<*>
        assertEquals(x.negated(), (neg.first() as List<*>).first())
        assertEquals(listOf(null), neg[1])
    }

    @Test
    fun homogeneousCoordinateRemainsConcreteWithContinuousTranslation() {
        val identityRow = listOf(0.0, -0.0, 1.0)
        // The earlier dot terms encounter both signs of zero as x crosses zero.
        val radius = AffineValue.input("r", RealInterval(-2.0, 3.0))
        val column = listOf(radius, -1.0, 1.0)
        assertEquals(1.0, op("*", identityRow, column))
        assertEquals(1.0, op("*", column, identityRow))
        assertEquals(1.0, op("*", listOf(1.0, radius), listOf(1.0, 0.0)))
        assertFailsWith<IntervalRefinement> {
            op("*", listOf(Double.POSITIVE_INFINITY, radius), listOf(0.0, 0.0))
        }
    }

    @Test
    fun zeroTermsPreservePositiveZeroAndAmbiguousUnderflow() {
        assertEquals(0.0.toRawBits(), (op("*", listOf(x), listOf(-0.0)) as Double).toRawBits())
        // The fused first term can round to -0; splitting yields +0.
        val result = op("*", listOf(-Double.MIN_VALUE, x), listOf(0.25, -0.0)) as RealInterval
        assertEquals((-0.0).toRawBits(), result.lower.toRawBits())
        assertEquals(0.0.toRawBits(), result.upper.toRawBits())
    }

    @Test
    fun invalidDimensionsAndEmptyColumnsMatchTheNativeDispatch() {
        val scalar = listOf(x, 1)
        val empty = emptyList<Any>()
        for ((a,b) in listOf(empty to scalar, scalar to listOf(1), scalar to listOf(1, "x"),
                listOf(listOf(x, 1), listOf(x)) to scalar, scalar to listOf(listOf(1), empty),
                listOf(x) to listOf(empty, empty), listOf("x", x) to listOf(empty, empty))) {
            assertNull(op("*", a, b))
        }
        assertEquals(empty, op("*", scalar, listOf(empty, false)))
        assertEquals(listOf(empty), op("*", listOf(scalar), listOf(empty, empty)))
    }

    @Test
    fun dotEnclosesBothFusedAndUnfusedNativeAccumulation() {
        val delta = Math.scalb(1.0, -27)
        val product = op("*", listOf(listOf(-1.0, 1 + delta), listOf(x, 1.0)),
            listOf(1.0, 1 - delta)) as List<*>
        check(product[0], -delta * delta, 0.0)
        val subnormal = op("*", listOf(RealInterval(Double.MIN_VALUE, Double.MIN_VALUE)), listOf(0.5))
        check(subnormal, 0.0, Double.MIN_VALUE)
        assertFailsWith<IntervalRefinement> {
            op("*", listOf(x), listOf(Double.MAX_VALUE))
        }
    }
}
