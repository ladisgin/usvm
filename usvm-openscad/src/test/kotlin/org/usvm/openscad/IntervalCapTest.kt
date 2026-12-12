package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IntervalCapTest {
    private fun engine(limit: Int = 1024) = GeometryExecution(limit, 1, continuousSearch = true) { _, _ ->
        error("An interval proof must not render the part")
    }

    private fun GeometryExecution.shape(name: String, vararg args: Pair<String, Any>, children: List<Any> = emptyList()) =
        node(listOf(name, args.map { it.first }, args.map { it.second }, children))

    private fun GeometryExecution.cutter(h: Any, vararg args: Pair<String, Any>) =
        shape("cylinder", "h" to h, "\$fn" to 24, *args)

    private fun GeometryExecution.plate(cut: List<Any>): List<Any> {
        val block = shape("cube", "size" to listOf(8, 8, RealInterval(3.2, 3.3)))
        val base = shape("translate", "v" to listOf(-4, -4, 0), children = block)
        val tool = shape("translate", "v" to listOf(0, 0, -0.01), children = cut)
        return shape("difference", children = base + tool)
    }

    private fun probe(lo: Double, hi: Double, kind: String = "disjoint_box") =
        """{"kind":"$kind","min":[-0.2,-0.2,$lo],"max":[0.2,0.2,$hi]}"""

    @Test
    fun emptyCuttersPreserveTheMaterialUnderTheAxis() = with(engine()) {
        val material = probe(0.1, 1.0, "contains_box")
        for (cut in listOf(
            cutter(4, "r" to 0),
            cutter(4, "d" to RealInterval(0.0, 0.0)),
            cutter(0, "r" to 2),
            cutter(RealInterval(-1.0, 0.0), "d" to 4, "center" to true),
        )) assertTrue(check(listOf(material, plate(cut))))
        assertEquals(0, evaluations)
    }

    @Test
    fun uncertainOrInvalidCuttersCannotBeTreatedAsEmpty() = with(engine()) {
        val material = probe(0.1, 1.0, "contains_box")
        for (cut in listOf(
            cutter(RealInterval(-0.2, 0.2), "r" to 2),
            cutter(0.001, "r" to 2),
            cutter(4, "r" to RealInterval(0.0, 2.0)),
            cutter(4, "r1" to 0, "r2" to 2),
            cutter(4, "d1" to 4, "d2" to 0),
            cutter(4, "r" to 0, "center" to 1),
            cutter(0, "r" to 2, "center" to "true"),
        )) {
            assertFailsWith<UnsupportedOperationException> { check(listOf(material, plate(cut))) }
        }
        assertEquals(0, evaluations)
    }

    @Test
    fun translatedCapsCoverAnEntireThroughChannelButNeverSkipAThinWeb() = with(engine()) {
        val full = probe(-0.1, 3.7)
        val bore = cutter(3.41, "r" to 1.5)
        assertTrue(check(listOf(full, plate(bore))))
        // Nested module calls can add groups without moving the cutter's caps.
        var nested = shape("translate", "v" to listOf(0, 0, 0), children = bore)
        repeat(6) { nested = shape("union", children = nested) }
        assertTrue(check(listOf(full, plate(nested))))
        // The uppermost 0.005 units of the tallest plate are still solid.
        assertFailsWith<IntervalRefinement> { check(listOf(full, plate(cutter(3.305, "r" to 1.5)))) }
        // Cutting from above the bottom face leaves a web even on the shortest plate.
        val lifted = shape("translate", "v" to listOf(0, 0, 0.015), children = bore)
        assertFailsWith<IntervalRefinement> { check(listOf(full, plate(lifted))) }
        assertEquals(0, evaluations)
    }

    @Test
    fun aRotationMustDiscardTheWorldZCapProbe() = with(engine()) {
        val body = cutter(RealInterval(3.0, 3.2), "r" to 2)
        assertTrue(check(listOf(probe(0.002, 0.003, "contains_box"), body)))
        val rotated = shape("rotate", "a" to listOf(90, 0, 0), children = body)
        // Local Z = -world Y. Reusing world Z instead would incorrectly prove containment.
        val near = """{"kind":"contains_box","min":[-0.2,-0.003,0.5],"max":[0.2,-0.002,1.0]}"""
        assertFailsWith<IntervalRefinement> { check(listOf(near, rotated)) }
        assertEquals(0, evaluations)
    }

    @Test
    fun eachHalfOfAChannelConsumesAFullTraversalAndReservesTheNextCheck() {
        // The midpoint -0.005 lies below the base and above the cutter's lower cap.
        val below = probe(-0.1, 0.09)
        val inside = probe(0.1, 1.0)
        val both = """{"kind":"all","checks":[$below,$inside]}"""
        // Five nodes per traversal. The first check needs the original box and both halves.
        for ((query, cost) in listOf(below to 15, both to 20)) {
            for (limit in listOf(cost - 1, cost)) with(engine(limit)) {
                val args = listOf(query, plate(cutter(3.41, "r" to 1.5)))
                if (limit < cost) assertFailsWith<IntervalRefinement> { check(args) }
                else assertTrue(check(args))
                assertEquals(0, evaluations)
            }
        }
    }

    @Test
    fun anEmptyLoopAtAConcreteCandidateDoesNotForceARender() = with(engine()) {
        val body = shape("cube", "size" to 4, "center" to true)
        val part = shape("difference", children = body + shape("union"))
        assertEquals(true, check(listOf(probe(0.1, 1.0, "contains_box"), part), proposeCandidate = true))
        assertEquals(1, pointDecisions)
        assertEquals(0, evaluations)
    }
}
