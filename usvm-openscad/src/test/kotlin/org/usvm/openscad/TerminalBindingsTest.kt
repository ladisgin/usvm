package org.usvm.openscad

import com.google.gson.JsonParser
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class TerminalBindingsTest {
    @Test
    fun collidingValuesSurviveGrowthAndNestedFrameRewinds() {
        val dd = DecisionDiagrams(listOf(1), maxNodes = 128)
        // Each string has the same JVM hash, including across resizes.
        val keys = List(96) { n ->
            (0..6).joinToString("") { if ((n and (1 shl it)) == 0) "Aa" else "BB" }
        }
        keys.forEachIndexed { i, key -> assertEquals(i, dd.constant(key)) }
        assertEquals(48, dd.releaseFrame(48, 95))
        assertEquals(48, dd.constant(keys[95]))
        assertEquals(3, dd.releaseFrame(12, 3))
        assertEquals(84L, dd.reclaimedNodes)
        assertEquals(96, dd.peakNodeCount)
        keys.forEachIndexed { i, key -> assertEquals(i, dd.constant(key)) }
    }

    @Test
    fun singletonReusesFormerBooleanHandlesWithoutStalePathsOrCounts() {
        val dd = DecisionDiagrams(emptyList(), maxNodes = 8)
        val yes = dd.constant(true)
        val no = dd.constant(false)
        dd.constant(null)
        assertEquals(BigInteger.ONE, dd.cardinality(yes))
        assertEquals(BigInteger.ZERO, dd.cardinality(no))
        repeat(5) { dd.constant(it.toDouble()) }
        assertFailsWith<DiagramBudgetExceeded> { dd.constant(5.0) }
        assertEquals(yes, dd.constant(true))
        assertEquals(0, dd.releaseFrame(0, 7))
        assertEquals(4.0, dd.evaluate(0, intArrayOf()))
        assertEquals(no, dd.constant(true))
        assertEquals(BigInteger.ONE, dd.cardinality(no))
        assertContentEquals(intArrayOf(), dd.witness(no))
        assertEquals(2, dd.constant(false))
        assertEquals(BigInteger.ZERO, dd.cardinality(2))
        assertNull(dd.witness(2))
        assertEquals(3, dd.constant(null))
        assertNull(dd.evaluate(3, intArrayOf()))
    }

    @Test
    fun boxedScalarsAndClosuresKeepTheirKeysAndCapturedHandles() {
        val dd = DecisionDiagrams(emptyList(), maxNodes = 32)
        assertNotEquals(dd.constant(0.0), dd.constant(-0.0))
        assertNotEquals(dd.constant(listOf(0.0)), dd.constant(listOf(-0.0)))
        assertEquals(dd.constant(Double.NaN), dd.constant(Double.fromBits(0x7ff8000000000001L)))
        val slot = dd.constant("saved")
        val first = FunctionValue("f", mapOf("v" to slot))
        val second = FunctionValue("f", mapOf("v" to slot))
        assertNotEquals(dd.constant(first), dd.constant(second))
        val escaped = dd.constant(listOf(listOf(first)))
        assertEquals(escaped, dd.releaseFrame(0, escaped))
        assertEquals(0L, dd.reclaimedNodes)
        assertEquals("saved", dd.evaluate(first.captured.getValue("v"), intArrayOf()))
    }

    @Test
    fun lexicalSnapshotSurvivesCompactionAndDynamicShadowingAcrossForks() {
        val updates = (1..18).joinToString(",") { """["n",["lit",$it]]""" }
        val ir = JsonParser.parseString("""{
            "inputs":{"x":[0,1]},
            "functions":{"f":{"params":[],"body":["vec",["var","n"],["dynamic","${'$'}v"]]}},
            "goal":["let",[["n",["lit",0]],["f",["closure","f"]],$updates,
                           ["${'$'}v",["lit",9]],["${'$'}v",["if",["var","x"],["lit",1],["lit",2]]]],
                ["op","==",["vec",["invoke",["var","f"],[]],["var","n"]],
                           ["vec",["vec",["lit",0],["op","-",["lit",2],["var","x"]]],["lit",18]]]]
        }""").asJsonObject
        val report = CorpusMachine.analyze(ir)
        assertEquals("no_violation", report["status"].asString)
        assertEquals(1, report["metrics"].asJsonObject["forks"].asInt)
        ir.addProperty("shareBindings", true)
        assertEquals(report, CorpusMachine.analyze(ir))
    }
}
