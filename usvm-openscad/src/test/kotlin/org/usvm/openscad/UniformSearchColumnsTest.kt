package org.usvm.openscad

import org.usvm.approximation.IntervalRealTheory
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class UniformSearchColumnsTest {
    private fun search(table: List<*>, column: Any, key: Any = 5.0, limit: Any = 1.0) =
        intervalOperation("search", listOf(listOf(key), table, limit, column), IntervalRealTheory, OrderFacts())

    @Test
    fun signedZeroAndFractionalColumnsGiveTheSameIndices() {
        val table = listOf(listOf(-0.0, 0.0), listOf(0.0, -0.0))
        val column = RealInterval(-0.9, Math.nextDown(2.0))
        for (zero in listOf(-0.0, 0.0)) {
            assertEquals(listOf(0.0), search(table, column, zero))
            assertEquals(listOf(listOf(0.0, 1.0)), search(table, column, zero, 0.0))
            assertEquals(listOf(0.0), search(table, RealInterval(-0.0, 1.0), zero))
        }
        assertEquals(listOf(emptyList<Double>()), search(table, RealInterval(2.0, 3.0)))
        // Do not overflow the last loop iteration at Int.MAX_VALUE.
        assertEquals(listOf(emptyList<Double>()), search(table, RealInterval(2147483646.0, 2147483649.0)))
    }

    @Test
    fun checkInteriorColumnsAndTheCompleteResult() {
        val column = AffineValue.input("x", RealInterval(0.0, 2.0))
        val split = assertFailsWith<IntervalRefinement> {
            search(listOf(listOf(5.0, 8.0, 5.0)), column)
        }
        assertEquals(IntervalSplitHint("x", Math.nextDown(1.0)), split.split)
        val rows = listOf(listOf(5.0, 5.0), listOf(3.0, 5.0))
        assertEquals(listOf(0.0), search(rows, RealInterval(0.0, 1.0)))
        assertFailsWith<IntervalRefinement> {
            search(rows, RealInterval(0.0, 1.0), limit = 0.0)
        }
        assertFailsWith<IntervalRefinement> {
            search(rows, RealInterval(0.0, 1.0), limit = RealInterval(0.0, 1.0))
        }
    }

    @Test
    fun accountForContinuousTableCellsAndUnresolvedComparisons() {
        val x = AffineValue.input("x", RealInterval(0.0, 1.0))
        assertEquals(listOf(0.0), search(listOf(listOf(x, x)), x, x))
        assertFailsWith<IntervalRefinement> {
            search(listOf(listOf(5.0, RealInterval(4.0, 6.0))), x)
        }
        val table = listOf(listOf(5.0, 6.0))
        assertFailsWith<UnsupportedOperationException> {
            IntervalCollections(OrderFacts()).search(listOf(listOf(5.0), table, 1.0, x)) { a, b ->
                if (b == 6.0) throw UnsupportedOperationException("Unavailable comparison")
                a == b
            }
        }
    }

    @Test
    fun stringNeedleRespectsCellTypesInTheSelectedDialect() {
        val column = RealInterval(0.0, 1.5)
        val cells = listOf(5.0, true, null, listOf(1.0))
        val args = listOf("5tu[", cells.map { listOf(it, it) }, 1.0, column)
        val collections = IntervalCollections(OrderFacts())
        val result = collections.search(args) { a, b -> a == b }
        if ((System.getenv("USVM_OPENSCAD_STANDARD") ?: "2021.01") != "2021.01") {
            assertEquals(emptyList<Any?>(), result)
            return
        }
        assertEquals(listOf(0.0, 1.0, 2.0, 3.0), result)
        val variable = RealInterval(5.0, 6.0)
        assertFailsWith<IntervalRefinement> {
            collections.search(listOf("5", listOf(listOf(5.0, variable)), 1.0, column)) { a, b -> a == b }
        }
    }

    @Test
    fun legacySearchDoesNotAssumeTheFirstCharacterOfLongCells() {
        val cells = listOf("abc".repeat(12), "я".repeat(8), (1..9).toList(), listOf(RealInterval(1.0, 2.0)))
        val legacy = (System.getenv("USVM_OPENSCAD_STANDARD") ?: "2021.01") == "2021.01"
        for (cell in cells) {
            val args = listOf("aя[", listOf(listOf(cell, cell)), 1.0, RealInterval(0.0, 1.5))
            fun find() = IntervalCollections(OrderFacts()).search(args) { a, b -> a == b }
            if (legacy) assertFailsWith<UnsupportedOperationException> { find() }
            else assertEquals(if (cell is String) listOf(0.0) else emptyList<Any?>(), find())
        }
    }

    @Test
    fun excessiveScansRefineBeforeComparingAnyRows() {
        val row = List(9) { 5.0 }
        for ((table, high) in listOf(listOf(row) to 8.0, List(4097) { row } to 1.0, listOf(row) to 2147483647.0)) {
            val args = listOf(listOf(5.0), table, 1.0, RealInterval(0.0, high))
            assertFailsWith<IntervalRefinement> {
                IntervalCollections(OrderFacts()).search(args) { _, _ -> error("unexpected scan") }
            }
        }
    }
}
