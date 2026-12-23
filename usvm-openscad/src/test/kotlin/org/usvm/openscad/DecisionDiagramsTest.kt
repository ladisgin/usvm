package org.usvm.openscad

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DecisionDiagramsTest {
    @Test
    fun recycledHandlesNeverRecoverAnEarlierBindingIdentity() {
        val dd = DecisionDiagrams(emptyList(), 16)
        val old = dd.constant(true)
        val oldToken = dd.leafIdentity(old)
        val mark = dd.nodeCount
        val local = dd.constant(0.0)
        val token = dd.leafIdentity(local)
        repeat(7) { dd.constant(it + 1.0) }
        dd.releaseFrame(mark, old)
        val next = dd.constant(-0.0)
        assertEquals(local, next)
        assertNotEquals(token, dd.leafIdentity(next))
        assertEquals(oldToken, dd.leafIdentity(dd.constant(true)))
    }

    @Test
    fun frameReclamationRespectsBothInspectionLimits() {
        for (nodes in listOf(7, 8)) for (elements in listOf(65536, 65537)) {
            val dd = DecisionDiagrams(emptyList(), maxNodes = 16)
            val older = dd.constant(true)
            val mark = dd.nodeCount
            repeat(nodes - 1) { dd.constant(it.toDouble()) }
            // Count the outer list entry as well as the nested elements.
            val matrix = listOf(List(elements - 1) { 0.5 })
            val result = dd.constant(matrix)
            val returned = dd.releaseFrame(mark, result)
            val released = nodes == 8 && elements == 65536
            assertEquals(if (released) mark else result, returned)
            assertEquals(if (released) 7L else 0L, dd.reclaimedNodes)
            assertEquals(true, dd.evaluate(older, intArrayOf()))
            assertEquals(matrix, dd.evaluate(returned, intArrayOf()))
            assertEquals(returned, dd.constant(matrix))
        }
    }

    @Test
    fun releasedBranchesAndCardinalitiesDoNotAliasNewHandles() {
        val dd = DecisionDiagrams(listOf(3), 16)
        val all = dd.constant(true)
        dd.constant(false)
        val mark = dd.nodeCount
        val first = dd.variable(0, listOf(true, false, false))
        assertEquals(BigInteger.ONE, dd.cardinality(first))
        repeat(7) { dd.constant(it.toDouble()) }
        assertEquals(all, dd.releaseFrame(mark, all))
        val second = dd.variable(0, listOf(true, true, false))
        assertEquals(first, second)
        assertEquals(2.toBigInteger(), dd.cardinality(second))
        val restored = dd.variable(0, listOf(true, false, false))
        assertNotEquals(second, restored)
        assertEquals(BigInteger.ONE, dd.cardinality(restored))
    }

    @Test
    fun restoresSharedResultsWithOldChildrenInReorderedDiagrams() {
        val dd = DecisionDiagrams(listOf(2, 3), 64, intArrayOf(1, 0))
        val x = dd.variable(0, listOf(0.0, 1.0))
        val y = dd.variable(1, listOf(2.0, 0.0, 2.0))
        val yes = dd.constant(true)
        val mark = dd.nodeCount
        repeat(12) { dd.constant("temporary$it") }
        fun sum() = dd.lift(yes, listOf(x, y)) { (it[0] as Double) + (it[1] as Double) }
        val result = dd.releaseFrame(mark, sum())
        assertEquals(12L, dd.reclaimedNodes)
        assertEquals(result, sum())
        assertEquals(x, dd.variable(0, listOf(0.0, 1.0)))
        for (i in 0..1) for (j in 0..2) {
            assertEquals(i + if (j == 1) 0.0 else 2.0, dd.evaluate(result, intArrayOf(i, j)))
        }
    }

    @Test
    fun deepReturnedGuardDoesNotUseTheJvmStack() {
        val dimensions = 4096
        val dd = DecisionDiagrams(List(dimensions) { 2 }, 3 * dimensions)
        val vars = List(dimensions) { dd.variable(it, listOf(false, true)) }
        val mark = dd.nodeCount
        repeat(8) { dd.constant(it.toDouble()) }
        val tuple = List(dimensions) { false }
        val result = dd.releaseFrame(mark, dd.outsideTuple(vars, tuple))
        assertEquals(8L, dd.reclaimedNodes)
        assertEquals(result, dd.outsideTuple(vars, tuple))
        assertEquals(false, dd.evaluate(result, IntArray(dimensions)))
        assertEquals(true, dd.evaluate(result, IntArray(dimensions).also { it[it.lastIndex] = 1 }))
    }

    @Test
    fun inspectionIsAtomicAcrossAllNewLeavesAndEdges() {
        for (oversize in listOf(false, true)) {
            val dd = DecisionDiagrams(listOf(2), 32)
            val mark = dd.nodeCount
            repeat(8) { dd.constant(it.toDouble()) }
            val a = List(32767) { 8.0 }
            val b = List(if (oversize) 32768 else 32767) { 9.0 }
            val old = dd.variable(0, listOf(a, b))
            val result = dd.releaseFrame(mark, old)
            assertEquals(if (oversize) 0L else 8L, dd.reclaimedNodes)
            assertEquals(result, dd.variable(0, listOf(a, b)))
        }
        val dd = DecisionDiagrams(listOf(2), 32)
        repeat(8) { dd.constant(it.toDouble()) }
        val closure = FunctionValue("f", mapOf("captured" to dd.constant("local")))
        val choices = listOf(true, listOf(listOf(closure)))
        val result = dd.variable(0, choices)
        assertEquals(result, dd.releaseFrame(0, result))
        assertEquals(0L, dd.reclaimedNodes)
        assertEquals(result, dd.variable(0, choices))
        assertEquals("local", dd.evaluate(closure.captured.getValue("captured"), intArrayOf(1)))
    }

    @Test
    fun irrelevantAxesDoNotExpandTheDomain() {
        val dd = DecisionDiagrams(List(100) { 2 }, maxNodes = 32)
        val a = dd.variable(4, listOf(true, false))
        val b = dd.variable(96, listOf(false, true))
        val mask = dd.and(a, b)
        assertEquals(BigInteger.ONE.shiftLeft(98), dd.cardinality(mask))
        assertEquals(BigInteger.ONE.shiftLeft(100), dd.cardinality(dd.constant(true)))
        val witness = dd.witness(mask)!!
        assertEquals(0, witness[4])
        assertEquals(1, witness[96])
        assertEquals(true, dd.evaluate(mask, witness))
        assertTrue(dd.nodeCount <= 6)
    }

    @Test
    fun equalCofactorsAndRepeatedTerminalTuplesAreShared() {
        val dd = DecisionDiagrams(listOf(3, 3), maxNodes = 64)
        val yes = dd.constant(true)
        val x = dd.variable(0, listOf(1, 2, 1))
        val y = dd.variable(1, listOf(3, 5, 3))
        var evaluations = 0
        val sum = dd.lift(yes, listOf(x, y)) {
            evaluations++
            (it[0] as Int) + (it[1] as Int)
        }
        assertEquals(4, evaluations)
        assertEquals(7, dd.evaluate(sum, intArrayOf(1, 1)))
        assertEquals(4, dd.evaluate(sum, intArrayOf(2, 2)))
        assertEquals(x, dd.lift(yes, listOf(x)) { it.single() })
        assertEquals(dd.constant(0), dd.lift(yes, listOf(x, x)) { (it[0] as Int) - (it[1] as Int) })
    }

    @Test
    fun unreachableTuplesNeverEvaluateThePrimitive() {
        val dd = DecisionDiagrams(listOf(3, 2), 64)
        val yes = dd.constant(true)
        val a = dd.variable(0, listOf(0, 1, 2))
        val nonzero = dd.lift(yes, listOf(a)) { (it.single() as Int) != 0 }
        val b = dd.variable(1, listOf(2, 6))
        val quotient = dd.lift(nonzero, listOf(a, b)) { (it[1] as Int) / (it[0] as Int) }
        assertNull(dd.evaluate(quotient, intArrayOf(0, 1)))
        assertEquals(3, dd.evaluate(quotient, intArrayOf(2, 1)))
        assertEquals(4.toBigInteger(), dd.cardinality(nonzero))
        val complement = dd.negate(nonzero)
        assertEquals(2.toBigInteger(), dd.cardinality(complement))
        assertNull(dd.witness(dd.and(complement, nonzero)))
        assertContentEquals(intArrayOf(1, 0), dd.witness(nonzero))
        val pathTruth = dd.truth(complement, b)
        assertEquals(complement, pathTruth)
    }

    @Test
    fun nodeBudgetStopsBeforeGrowingUniqueTable() {
        val dd = DecisionDiagrams(listOf(2), 2)
        assertNotEquals(dd.constant(1), dd.constant(2))
        assertFailsWith<DiagramBudgetExceeded> { dd.variable(0, listOf(1, 2)) }
        assertEquals(2, dd.nodeCount)
    }
}
