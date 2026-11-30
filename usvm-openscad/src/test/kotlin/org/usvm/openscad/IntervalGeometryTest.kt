package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
