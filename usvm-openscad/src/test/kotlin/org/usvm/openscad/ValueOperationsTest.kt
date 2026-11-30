package org.usvm.openscad

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ValueOperationsTest {
    private fun op(name: String, vararg arguments: Any?) = ValueOperations.apply(name, arguments.toList())

    @Test
    fun undefinedAndBinary64FollowOpenSCAD() {
        assertNull(op("<", op("max", emptyList<Int>()), 3))
        assertTrue(op("==", null, null) as Boolean)
        assertFalse(ValueOperations.truth(null))
        assertTrue(ValueOperations.truth(Double.NaN))
        assertEquals(false, op("==", Double.NaN, Double.NaN))
        assertEquals(false, op("is_num", Double.NaN))
        assertEquals(true, op("is_num", Double.POSITIVE_INFINITY))
        assertEquals(-1.0, op("%", -7, 3))
        assertEquals(Double.POSITIVE_INFINITY, op("/", 1, 0))
    }

    @Test
    fun acosReturnsDegreesAndPreservesTheDistinctionBetweenNanAndUndef() {
        assertEquals(60.0, op("acos", 0.5))
        assertEquals(120.0, op("acos", -0.5))
        assertEquals(90.0, op("acos", 0))
        assertEquals(180.0, op("acos", -1))
        assertEquals(0.0, op("acos", 1))
        assertTrue((op("acos", 2) as Double).isNaN())
        assertNull(op("acos", true))
        assertNull(op("acos", 0, 1))
    }

    @Test
    fun rangesPreserveTypeOrderAndStep() {
        val reverse = op("range", 3, 1)
        assertEquals(listOf(1.0, 2.0, 3.0), ValueOperations.iterate(reverse))
        assertEquals(false, op("is_list", reverse))
        assertNull(op("len", reverse))
        assertEquals(1.0, op("index", reverse, 1))
        assertEquals(emptyList<Any?>(), ValueOperations.iterate(op("range", 3, 1, 1)))
        assertEquals(listOf(3.0, 2.0, 1.0), ValueOperations.iterate(op("range", 3, -1, 1)))
        assertEquals(4, ValueOperations.iterate(op("range", 0, 0.1, 0.3)).size)
        assertFailsWith<UnsupportedOperationException> { ValueOperations.iterate(op("range", 0, 1e12)) }
    }

    @Test
    fun vectorsRetainShapeAndUndefAtMissingIndices() {
        assertEquals(listOf(6.0, 8.0), op("+", listOf(1, 2, 3), listOf(5, 6)))
        assertNull(op("index", listOf(1, 2), -1))
        assertEquals(listOf(11.0), op("*", listOf(1, 2), listOf(listOf(3), listOf(4))))
        assertEquals(listOf(2.0, 1.0), op("/", 2, listOf(1, 2)))
        assertEquals(true, op("<", listOf(listOf(1, 2)), listOf(listOf(1, 3))))
        assertEquals(false, op("==", listOf(true), listOf(1)))
        assertNull(op("<", listOf(null), listOf(3)))
    }

    @Test
    fun translatesTwoAndThreeDimensionalOffsetsAtTheChildPosition() {
        val child = listOf(1, 2, 3)
        assertEquals(listOf(4.0, 6.0, 3.0), op("translate_point", listOf(3, 4), child))
        assertEquals(listOf(4.0, 6.0, 8.0), op("translate_point", listOf(3, 4, 5), child))
        val inner = op("translate_point", listOf(3, 4, 5), child)
        assertEquals(listOf(6.0, 5.0, 8.0), op("translate_point", listOf(2, -1), inner))
        assertFailsWith<UnsupportedOperationException> { op("translate_point", listOf(3), child) }
    }

    @Test
    fun lookupBracketsUnsortedKeysAndKeepsTheirFirstValues() {
        val rows = listOf(listOf(2, 20), listOf(0, 0), listOf(1, 3), listOf(1, 9))
        assertEquals(0.0, op("lookup", -1, rows))
        assertEquals(3.0, op("lookup", 1, rows))
        assertEquals(11.5, op("lookup", 1.5, rows))
        assertEquals(20.0, op("lookup", 3, rows))
        assertEquals(10.0, op("lookup", 3, listOf(listOf(1, 10))))
        assertEquals(50.0, op("lookup", 1, listOf(listOf(0, 0), "skip", listOf(2, 100))))
        assertNull(op("lookup", 0, listOf(listOf(1, 10, 7), listOf(2, 20))))
        assertNull(op("lookup", 0, listOf(listOf(1, "value"))))
        assertNull(op("lookup", true, rows))
        assertNull(op("lookup", Double.POSITIVE_INFINITY, rows))
        assertNull(op("lookup", 1, emptyList<Any?>()))
        assertTrue((op("lookup", 0, listOf(listOf(Double.NaN, 4), listOf(2, 8))) as Double).isNaN())
    }

    @Test
    fun searchesMatchTheConcreteInterpreter() {
        assertEquals(listOf(0.0, 1.0), op("search", "abc", "abab"))
        assertEquals(listOf(1.0), op("search", listOf(true), listOf(false, true, "alt"), 1, null))
        assertEquals(listOf(0.0), op("search", listOf(listOf(1, 2)), listOf(listOf(1, 2))))
        assertEquals(listOf(emptyList<Int>(), 0.0, 2.0), op("search", listOf(1, 2, 3), listOf(2, 2, 3)))
        assertEquals(listOf(0.0), op("search", "a", "abc", 1, 1))
        assertEquals(listOf(emptyList<Any?>()), op("search", listOf("a"), "abc"))
        assertEquals(listOf(emptyList<Any?>()), op("search", listOf(2), null, 1))
        assertEquals(listOf(emptyList<Any?>()), op("search", "a", false, 0))
        assertEquals("0.0000123456", op("str", 1.23456e-5))
        assertEquals("1.23456e-6", op("str", 1.23456e-6))
        assertEquals(2.0, op("len", "🦊a"))
        assertEquals("🦊", op("index", "🦊a", 0))
    }
}
