package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IntervalGeometryTest {
    private val kernel = GeometryExecution(1024, 4) { _, _ -> error("A universal box proof must not call the renderer") }

    private fun node(name: String, vararg args: Pair<String?, Any?>, children: List<Any> = emptyList()) =
        kernel.node(listOf(name, args.map { it.first }, args.map { it.second }, children))

    private fun check(kind: String, shape: List<Any>, low: List<Double>, high: List<Double>): Boolean =
        kernel.check(listOf("""{"kind":"$kind","min":$low,"max":$high}""", shape))

    @Test
    fun malformedRawContractsCannotReceiveAnIntervalProof() {
        val body = node("cube", "size" to RealInterval(3.0, 4.0))
        val good = """{"max":[1,1,1],"min":[0.2,0.2,0.2],"kind":"contains_box"}"""
        val duplicate = good.replace(""""kind":""", """"kind":"disjoint_box","kind":""")
        fun group(check: String) = """{"checks":[$check],"kind":"all"}"""
        var nested = good
        repeat(65) { nested = group(nested) }
        for (invalid in listOf(duplicate, group(group(duplicate)),
                good.replace(""""min":""", """"min":[0,0,0],"min":"""),
                good + "null", good + " trailing", good.dropLast(1), good.replace("1,1,1", "1,1,1,"),
                good.replace("1,1,1", "1,1,true"), good.replace("1,1,1", "1,1,1e9999"),
                good.replace("1,1,1", "1,1"), good.replace("1,1,1", "1,1,1,1"), nested)) {
            assertFailsWith<UnsupportedOperationException> { kernel.check(listOf(invalid, body)) }
        }
        assertTrue(kernel.check(listOf(group(group(good)), body)))
        assertEquals(0, kernel.evaluations)
    }

    @Test
    fun intervalBoundsRequireTheWholeRangeToMeetTheTarget() {
        val goal = IntervalGeometryCheck.AxisBounds(2, null, 4.0, 0.5)
        val min = RealInterval(-10.0, 0.0)
        assertTrue(goal.check(min to RealInterval(3.5, 4.5)))
        assertFalse(goal.check(min to RealInterval(2.5, 3.0)))
        assertFailsWith<IntervalRefinement> { goal.check(min to RealInterval(4.25, 4.75)) }
        assertFailsWith<IntervalRefinement> { goal.check(min to RealInterval(3.0, 5.0)) }
    }

    @Test
    fun boundsAndTheirPointCandidatesStayAnalyticalInContinuousSearch() {
        val engine = GeometryExecution(64, 1, continuousSearch = true) { _, _ -> error("unexpected renderer call") }
        fun body(height: Any) = engine.node(listOf("cube", listOf("size"), listOf(listOf(2, 2, height)), emptyList<Any>()))
        val good = """{"kind":"bounds","min":[null,null,0],"max":[null,null,10],"tolerance":0.1}"""
        val query = """{"kind":"all","checks":[$good,$good]}"""
        assertTrue(engine.check(listOf(query, body(RealInterval(9.99, 10.01)))))
        assertFalse(engine.check(listOf(good, body(9.0))))
        assertFailsWith<IntervalRefinement> { engine.check(listOf(good, body(RealInterval(8.0, 12.0)))) }
        assertEquals(3, engine.boundsChecks)
        assertEquals(0, engine.evaluations)
    }

    @Test
    fun boundsCheckEachRequestedAxisAndLeaveUnrequestedAxesFree() {
        val shape = node("cube", "size" to listOf(2, 4, RealInterval(8.0, 12.0)), "center" to true)
        val partial = """{"kind":"bounds","min":[-1,null,null],"max":[1,2,null],"tolerance":0.001}"""
        assertTrue(kernel.check(listOf(partial, shape)))
        assertEquals(2, kernel.boundsChecks)
        assertFalse(kernel.check(listOf(partial.replace("1,2,null", "1,3,null"), shape)))
        assertFailsWith<IntervalRefinement> {
            kernel.check(listOf(partial.replace("1,2,null", "1,2,5"), shape))
        }
        assertFailsWith<UnsupportedOperationException> {
            kernel.check(listOf(partial.replace("-1,null,null", "9,null,null"), shape))
        }
        val empty = """{"kind":"bounds","min":[null,null,null],"max":[null,null,null]}"""
        assertFailsWith<UnsupportedOperationException> { kernel.check(listOf(empty, shape)) }
        assertEquals(0, kernel.evaluations)
    }

    @Test
    fun nativeHorizontalBoundsApplyOnlyToAnIdenticalConstantTree() {
        var renders = 0
        val engine = GeometryExecution(64, 2, continuousSearch = true) { _, _ -> renders++; false }
        fun shape(r: Any) = engine.node(listOf("sphere", listOf("r"), listOf(r), emptyList<Any>()))
        val horizontal = """{"kind":"bounds","min":[1,null,null],"max":[null,null,null]}"""
        val fixed = listOf(horizontal, shape(2))
        assertFalse(engine.check(fixed))
        assertFalse(engine.check(fixed))
        assertEquals(1, engine.cacheHits)
        assertFailsWith<IntervalRefinement> { engine.check(listOf(horizontal, shape(RealInterval(2.0, 3.0)))) }
        assertEquals(1, renders)
    }

    @Test
    fun differenceKeepsASymbolicThroughHoleAndMaterialForAllDiameters() {
        fun cylinder(h: Int, d: Any) = node("cylinder", "h" to h, "d" to d, "\$fn" to 32.0)
        val cutter = node("translate", "v" to listOf(0, 0, -1), children = cylinder(13, RealInterval(4.0, 8.0)))
        val body = node("difference", children = cylinder(10, 20) + cutter)
        assertTrue(check("disjoint_box", body, listOf(-1.0, -1.0, 0.0), listOf(1.0, 1.0, 10.0)))
        assertTrue(check("contains_box", body, listOf(6.0, -0.5, 1.0), listOf(7.0, 0.5, 9.0)))
        assertEquals(2, kernel.boxChecks)
        assertEquals(0, kernel.evaluations)
    }

    @Test
    fun polygonInradiusAndUncertainOffsetsLimitContainment() {
        val triangle = node("cylinder", "h" to 5, "r" to RealInterval(9.0, 10.0), "\$fn" to 3)
        assertFailsWith<IntervalRefinement> {
            check("contains_box", triangle, listOf(-8.0, 0.0, 1.0), listOf(-7.0, 1.0, 2.0))
        }
        val body = node("cube", null to listOf(2, 4, 6), "center" to true)
        val sliding = node("translate", null to listOf(RealInterval(-4.0, 4.0), 0, 0), children = body)
        assertFailsWith<IntervalRefinement> {
            check("contains_box", sliding, listOf(-0.1, -0.1, -0.1), listOf(0.1, 0.1, 0.1))
        }
        assertTrue(check("disjoint_box", sliding, listOf(6.0, 0.0, 0.0), listOf(7.0, 1.0, 1.0)))
    }

    @Test
    fun continuesOnlyForSupportedCSGAndPreservesConservativeBoundary() {
        val body = node("cube", "size" to RealInterval(4.0, 5.0))
        val cap = node("cube", "size" to 6.0)
        val common = node("intersection", children = body + cap)
        assertTrue(check("contains_box", common, listOf(1.0, 1.0, 1.0), listOf(3.0, 3.0, 3.0)))
        assertFailsWith<IntervalRefinement> {
            check("contains_box", common, listOf(1.0, 1.0, 1.0), listOf(4.0, 3.0, 3.0))
        }
        for (unhandled in listOf(node("rotate", null to 90, children = body),
                node("cylinder", "r" to RealInterval(4.0, 5.0)))) {
            assertFailsWith<UnsupportedOperationException> {
                check("disjoint_box", unhandled, listOf(10.0, 10.0, 10.0), listOf(11.0, 11.0, 11.0))
            }
        }
    }

    @Test
    fun straightExtrusionsReuseTheFixedSectionAcrossHeightBoxes() {
        val calls = mutableListOf<String>()
        val engine = GeometryExecution(100, 3) { source, contract ->
            assertTrue("linear_extrude(height=2,center=false" in source)
            assertTrue("circle(" in source)
            calls.add(contract)
            !contract.contains("disjoint_box")
        }
        val circle = engine.node(listOf("circle", listOf("r"), listOf(8.0), emptyList<Any>()))
        val query = """{"kind":"contains_box","min":[1,1,1],"max":[2,2,2]}"""
        for (h in listOf(RealInterval(4.0, 9.0), RealInterval(5.0, 6.0))) {
            val shape = engine.node(listOf("linear_extrude", listOf("height"), listOf(h), circle))
            assertTrue(engine.check(listOf(query, shape)))
        }
        assertEquals(3, calls.size)
        assertEquals(3, engine.sectionEvaluations)
        assertEquals(engine.sectionEvaluations, engine.evaluations)
        val short = engine.node(listOf("linear_extrude", listOf("height"), listOf(RealInterval(1.0, 1.5)), circle))
        assertFailsWith<IntervalRefinement> { engine.check(listOf(query, short)) }
    }

    @Test
    fun twistedScaledAndVaryingPlanarProfilesRequireRefinementOrAnotherEngine() {
        val query = """{"kind":"disjoint_box","min":[10,10,10],"max":[11,11,11]}"""
        val fixed = node("square", "size" to 5)
        for (options in listOf(arrayOf("twist" to 30), arrayOf("scale" to 2), arrayOf("slices" to 8))) {
            val shape = node("linear_extrude", "height" to RealInterval(1.0, 5.0), *options, children = fixed)
            assertFailsWith<UnsupportedOperationException> { kernel.check(listOf(query, shape)) }
        }
        val varying = node("circle", "r" to RealInterval(2.0, 3.0))
        val extrusion = node("linear_extrude", "height" to RealInterval(1.0, 5.0), children = varying)
        assertFailsWith<UnsupportedOperationException> { kernel.check(listOf(query, extrusion)) }
    }

    @Test
    fun rectangularSectionsRespectCenteringAndUncertainEdges() {
        val section = node("square", "size" to listOf(RealInterval(4.0, 6.0), 8), "center" to true)
        val shape = node("linear_extrude", "height" to RealInterval(3.0, 5.0), children = section)
        assertTrue(check("contains_box", shape, listOf(-1.9, -3.9, 0.1), listOf(1.9, 3.9, 2.9)))
        assertTrue(check("disjoint_box", shape, listOf(3.1, 0.0, 0.1), listOf(4.0, 1.0, 1.0)))
        assertFailsWith<IntervalRefinement> {
            check("contains_box", shape, listOf(1.9, 0.0, 0.1), listOf(2.1, 1.0, 1.0))
        }
        val invalid = node("square", "size" to RealInterval(-1.0, 2.0))
        val broken = node("linear_extrude", "height" to 3, children = invalid)
        assertFailsWith<UnsupportedOperationException> {
            check("disjoint_box", broken, listOf(0.0, 0.0, 10.0), listOf(1.0, 1.0, 11.0))
        }
        assertEquals(0, kernel.evaluations)
    }

    @Test
    fun hollowPrismRetainsItsExteriorButNotItsInterior() {
        fun frame(bore: RealInterval): List<Any> {
            val rim = node("square", "size" to 10, "center" to true)
            val cut = node("square", "size" to bore, "center" to true)
            val section = node("difference", children = rim + cut)
            return node("linear_extrude", "height" to 5, children = section)
        }
        val shape = frame(RealInterval(6.0, 8.0))
        assertTrue(check("disjoint_box", shape, listOf(-2.0, -2.0, 1.0), listOf(2.0, 2.0, 3.0)))
        assertTrue(check("contains_box", shape, listOf(-4.8, -4.8, 1.0), listOf(4.8, -4.1, 2.0)))
        assertFailsWith<IntervalRefinement> {
            check("disjoint_box", shape, listOf(3.4, 0.0, 1.0), listOf(3.6, 1.0, 2.0))
        }
        for (bore in listOf(RealInterval(8.0, 10.0), RealInterval(9.95, 9.99), RealInterval(0.0, 5.0))) {
            assertFailsWith<UnsupportedOperationException> {
                check("disjoint_box", frame(bore), listOf(-1.0, -1.0, 1.0), listOf(1.0, 1.0, 3.0))
            }
        }
        assertEquals(0, kernel.evaluations)
    }

    @Test
    fun facetedSphereUsesLatitudesAndLongitudeBisectors() {
        val shape = node("sphere", "r" to RealInterval(10.0, 10.1), "\$fn" to 8)
        assertTrue(check("contains_box", shape, listOf(-4.0, -4.0, -4.0), listOf(4.0, 4.0, 4.0)))
        assertTrue(check("disjoint_box", shape, listOf(8.7, 3.55, -0.1), listOf(8.8, 3.65, 0.1)))
        assertTrue(check("disjoint_box", shape, listOf(-0.1, -0.1, -9.6), listOf(0.1, 0.1, -9.5)))
        assertFailsWith<IntervalRefinement> {
            check("contains_box", shape, listOf(-0.1, -0.1, 9.2), listOf(0.1, 0.1, 9.4))
        }
        val invalid = node("sphere", "d" to RealInterval(4.0, 8.0), "\$fn" to 64)
        assertFailsWith<UnsupportedOperationException> {
            check("contains_box", invalid, listOf(0.0, 0.0, 0.0), listOf(0.1, 0.1, 0.1))
        }
        assertEquals(0, kernel.evaluations)
    }
}
