package org.usvm.openscad

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ValueOperationsTest {
    @Test
    fun seededDrawsMatchOpenScadAcrossStateRefills() {
        val reference = mapOf(
            17.0 to listOf(0.18177777186377556, 0.8442338422244849, 0.4711995832704391, 0.578764169989762),
            -1.0 to listOf(0.11160666544400902, 0.5626933742110578, 0.15308017071776048, 0.510390578603829),
            1.5 to listOf(0.776800445502774, 0.024930899775745773, 0.07321491592810622, 0.6210361053230994),
        )
        for ((seed, expected) in reference) {
            val samples = scadRandom(listOf(1, 0, -626.75, seed))!!
            assertEquals(626, samples.size)
            assertEquals(expected, listOf(0, 1, 312, 625).map(samples::get))
        }
        assertEquals(listOf(7.0, 7.0), scadRandom(listOf(7, 7, 2)))
        for (seeds in listOf(emptyList(), listOf(17.0))) {
            for (zero in listOf(0.0, -0.0)) {
                val sample = scadRandom(listOf(zero, -zero, 1.0) + seeds)!!.single()
                assertEquals(zero.toRawBits(), sample.toRawBits())
            }
        }
        assertEquals(emptyList<Double>(), scadRandom(listOf(0, 1, 0)))
        assertFailsWith<UnsupportedOperationException> { scadRandom(listOf(0, 1, 2)) }
        assertFailsWith<UnsupportedOperationException> { scadRandom(listOf(0, 1, 100001, 42)) }
        assertNull(scadRandom(listOf(0, 1, "two", 42)))
    }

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
    fun ordinalUsesTheFirstUnicodeScalar() {
        assertEquals(65.0, op("ord", "ABC"))
        assertEquals(129418.0, op("ord", "🦊A"))
        for (value in listOf("", null, 65, listOf("A"), "A\uD800")) assertNull(op("ord", value))
    }

    @Test
    fun charactersConcatenateScalarsVectorsAndRanges() {
        assertEquals("", op("chr"))
        assertEquals("A🦊BC", op("chr", 65.9, listOf(129418, listOf(true, 66)), null, "D", 67))
        for (point in listOf(1, 0xD7FF, 0xE000, 0xFFFF, 0x10FFFF)) {
            assertEquals(point.toDouble(), op("ord", op("chr", point)))
        }
        for (point in listOf(-1, 0, 0xD800, 0xDFFF, 0x110000, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals("", op("chr", point))
        }
        assertEquals("CBA", op("chr", op("range", 67, -1, 65)))
        assertEquals(9999, (op("chr", op("range", 1, 9999)) as String).length)
        assertEquals("A", op("chr", op("range", 1, 10000), 65))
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
    fun crossChecksComponentTypesByDimension() {
        assertEquals(-6.0, op("cross", listOf(true, 2), listOf(3, "x")))
        val axis = listOf(0, 1, 0)
        for (x in listOf(Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, true, null)) {
            assertNull(op("cross", listOf(x, 0, 0), axis))
            assertNull(op("cross", axis, listOf(1, 0, x)))
        }
    }

    @Test
    fun rangeEqualityUsesSequenceLengthButPreservesTheWrittenEnd() {
        val a = op("range", 1, 1, 3)
        val b = op("range", 1, 1, 3.1)
        assertEquals(true, op("==", a, b))
        assertEquals(true, op("==", listOf(a), listOf(b)))
        assertEquals(3.1, op("member", b, "end"))
        assertEquals(false, op("==", a, op("range", 1, 1, 4)))
        assertEquals(false, op("==", op("range", 1, 1, 1), op("range", 1, 2, 1)))
        assertEquals(true, op("==", op("range", 2, 1, 1), op("range", 1, -1, 2)))
        assertEquals(true, op("==", op("range", 1, 0, 2), op("range", 1, 0, 3)))
        assertEquals(false, op("==", op("range", 1, 0, 1), op("range", 1, 0, 3)))
        assertEquals(true, op("==", op("range", 1, 1, 4_294_967_295.0), op("range", 1, 1, 1e15)))
    }

    @Test
    fun powersOfUnitsAgreeWithNativeSpecialValues() {
        for (name in listOf("pow", "^")) {
            assertEquals(1.0, op(name, 1, Double.NaN))
            assertTrue((op(name, -1, Double.NaN) as Double).isNaN())
            for (e in listOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
                assertEquals(1.0, op(name, -1, e))
                assertEquals(1.0, op(name, 1, e))
            }
            assertNull(op(name, 1, null))
        }
    }

    @Test
    fun numberStringsRoundBinaryValuesBeforeChoosingNotation() {
        for ((x, expected) in listOf(
            1.234565 to "1.23456", 1.234575 to "1.23457",
            123456.5 to "123457", -123456.5 to "-123457",
            1.015625 to "1.01563", 9.999994e-6 to "9.99999e-6",
            9.999996e-6 to "0.00001", 999999.4 to "999999", 999999.5 to "1e+6",
            1e-100 to "1e-100", -0.0 to "0"
        )) assertEquals(expected, op("str", x), x.toString())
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
