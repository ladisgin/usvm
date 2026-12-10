package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdealZSupportTest {
    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)
    private fun move(z: Any, n: BoundsNode) = node("translate", "v" to listOf(0, 0, z), children = listOf(n))
    private val cube = node("cube", "size" to 2, "center" to true)
    private val range = AffineValue.input("r", RealInterval(4.0, 9.0))
    private fun report(n: BoundsNode, lo: Double, hi: Double) = idealCsgZObservation(listOf(n),
        IntervalGeometryCheck.AxisBounds(2, lo, hi, 0.001))

    @Test
    fun aTranslatedHullAndAMinkowskiOperandPreserveCorrelatedSupport() {
        val shifted = move(range, node("hull", children = listOf(cube, move(3, cube))))
        val sum = node("minkowski", children = listOf(shifted, move(range.negated(), cube)))
        assertEquals("satisfied", assertNotNull(report(sum, -2.0, 5.0))["relation"].asString)
        assertEquals("violated", assertNotNull(report(sum, -2.0, 6.0))["relation"].asString)
        assertEquals("undetermined", assertNotNull(report(shifted, 4.0, 9.0))["relation"].asString)
    }

    @Test
    fun integerIntervalTranslationsCarryBothEndpointsThroughAnAffineSum() {
        val unit = node("cube", "size" to 1)
        for ((lo, hi) in listOf(1.0 to 2.0, -3.0 to -2.0, -2.0 to -1.0)) {
            val shift = RealInterval(lo, hi)
            val sum = node("minkowski", children = listOf(move(shift, unit), unit))
            val observed = assertNotNull(report(sum, hi, hi + 2))
            for ((field, offset) in listOf("attainedMinZ" to 0.0, "attainedMaxZ" to 2.0)) {
                val ends = observed.getAsJsonArray(field)
                assertTrue(ends[0].asDouble <= lo + offset && ends[1].asDouble >= hi + offset,
                    "$field must cover both endpoints of $shift: $ends")
            }
            assertEquals("undetermined", observed["relation"].asString)
        }
    }

    @Test
    fun reflectionReversesSupportAndShearHasNoCertificate() {
        fun matrix(zx: Int) = listOf(listOf(1,0,0,0), listOf(0,1,0,0),
            listOf(zx,0,-1,3), listOf(0,0,0,1))
        fun reflected(zx: Int) = node("multmatrix", "m" to matrix(zx), children = listOf(move(7,cube)))
        assertEquals("satisfied", assertNotNull(report(reflected(0), -5.0, -3.0))["relation"].asString)
        assertNull(report(reflected(1), -5.0, -3.0))
    }

    @Test
    fun unsupportedOrEmptySummandsCannotSupplyMaterial() {
        assertNull(report(node("minkowski", children = listOf(cube, node("union"))), -1.0, 1.0))
        assertNull(report(node("union", children = listOf(cube, node("difference", children = listOf(cube,cube)))),
            -1.0, 1.0))
        assertNull(report(node("cube", "size" to listOf(0,1,2)), 0.0, 2.0))
    }

    @Test
    fun theObservationIsOnlyEmittedOnRequestedTraceEntries() {
        val cube = """["op","geom_node",["lit","cube"],["lit",["size"]],["vec",["var","r"]],["lit",[]]]"""
        val hull = """["op","geom_node",["lit","hull"],["lit",[]],["lit",[]],$cube]"""
        val check = """["op","geom_check",["lit","{\"kind\":\"bounds\",\"min\":[null,null,0],\"max\":[null,null,null],\"tolerance\":0.001}"],$hull]"""
        val p = com.google.gson.JsonParser.parseString(
            """{"inputs":{"r":[1]},"continuousInputs":{"r":[1,2]},"intervalMaxBoxes":1,"goal":$check}"""
        ).asJsonObject
        val baseline = CorpusMachine.analyze(p)
        p.addProperty("intervalTraceLimit", 1)
        val traced = CorpusMachine.analyze(p)
        val events = traced.remove("intervalTrace").asJsonArray
        assertEquals(1, events.size())
        val observation = events[0].asJsonObject["idealCsgZ"].asJsonObject
        assertEquals("satisfied", observation["relation"].asString)
        assertEquals("evaluated_csg_tree", observation["scope"].asString)
        assertEquals(baseline, traced)
    }

    @Test
    fun aSatisfiedIdealQueryLeavesTheNativeBoundsUnresolved() {
        val g = GeometryExecution(64, 1, continuousSearch = true) { _, _ -> error("unexpected render") }
        val cube = g.node(listOf("cube", listOf("size"), listOf(2), emptyList<Any>()))
        val hull = g.node(listOf("hull", emptyList<Any>(), emptyList<Any>(), cube))
        var relation: String? = null
        g.onUnresolvedZ = { relation = it["relation"].asString }
        val contract = """{"kind":"bounds","min":[null,null,0],"max":[null,null,2],"tolerance":0.001}"""
        assertFailsWith<IntervalRefinement> { g.check(listOf(contract, hull)) }
        assertEquals("satisfied", relation)
        assertEquals(0, g.evaluations)
    }
}
