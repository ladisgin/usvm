package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InteriorStripTest {
    private fun engine(limit: Int = 1024) = GeometryExecution(limit, 1, continuousSearch = true) { _, _ ->
        error("A proof of an interior web must not render the part")
    }

    private fun GeometryExecution.shape(name: String, vararg args: Pair<String, Any>, children: List<Any> = emptyList()) =
        node(listOf(name, args.map { it.first }, args.map { it.second }, children))

    private val probe = """{"kind":"intersects_box","min":[-1,-1,-1],"max":[1,1,1]}"""

    @Test
    fun theCapsOfOppositeBoresCanLeaveAShiftedWeb() = with(engine()) {
        val base = shape("cube", "size" to 4, "center" to true)
        val cutter = shape("cylinder", "h" to 3, "r" to 2, "\$fn" to 16, "center" to true)
        fun cut(z: Any) = shape("translate", "v" to listOf(0, 0, z), children = cutter)
        val bottom = cut(RealInterval(-1.41, -1.39))
        fun plate(top: RealInterval) = shape("difference", children = base + bottom + cut(top))
        // The inner caps range over [0.09,0.11] and [0.19,0.21].
        val web = plate(RealInterval(1.69, 1.71))
        assertTrue(check(listOf(probe, web)))
        assertFailsWith<IntervalRefinement> { check(listOf(probe.replace("intersects", "contains"), web)) }
        // At some inputs the second cutter reaches the first one.
        assertFailsWith<IntervalRefinement> { check(listOf(probe, plate(RealInterval(1.59, 1.71)))) }
        assertEquals(0, evaluations)
    }

    @Test
    fun theTreeAndTheFollowingClauseBothNeedATraversal() {
        val partial = """{"kind":"intersects_box","min":[1,1,-1],"max":[2,2,1]}"""
        val inside = """{"kind":"contains_box","min":[1,1,0.03],"max":[2,2,0.07]}"""
        val both = """{"kind":"all","checks":[$partial,$inside]}"""
        val size = listOf(4, 4, RealInterval(0.1, 0.2))
        // Whole probe, six outer strips, tree, gap below the layer, layer itself.
        for ((contract, cost) in listOf(partial to 10, both to 11)) {
            for (limit in listOf(cost - 1, cost)) with(engine(limit)) {
                val query = listOf(contract, shape("cube", "size" to size))
                if (limit < cost) assertFailsWith<IntervalRefinement> { check(query) }
                else assertTrue(check(query))
            }
        }
        val tree = listOf(BoundsNode("cube", listOf("size"), listOf(size), emptyList()))
        val ideal = readIdealCsgContract(JsonParser.parseString(partial))
        assertEquals("undetermined", idealSpatialObservation(tree, ideal, 9)["relation"].asString)
        assertEquals("satisfied", idealSpatialObservation(tree, ideal, 10)["relation"].asString)
    }

    @Test
    fun twoNarrowDirectionsLeaveTheThirdAxisIntact() {
        val probeBox = GeometryBox(List(3) { RealInterval(-1.0, 1.0) })
        val bar = BoundsNode("cube", listOf("size", "center"), listOf(listOf(.5, 4, .25), true), emptyList())
        assertTrue(overlapsByStrips(probeBox, 100, { listOf(bar) }) { sub ->
            val (x, y, z) = sub.axes
            if (x.lower > -.25 && x.upper < .25 && y == probeBox.axes[1] && z.lower > -.125 && z.upper < .125)
                BoxRelation.INSIDE else BoxRelation.UNKNOWN
        })
    }

    @Test
    fun partiallyFilledProjectionsAloneAreInsufficient() {
        val box = GeometryBox(List(3) { RealInterval(-1.0, 1.0) })
        val body = BoundsNode("cube", listOf("size", "center"), listOf(.5, true), emptyList())
        val other = body.copy(values = listOf(.25, true))
        var strips = 0
        var boxes = 0
        fun search(limit: Int, found: Boolean) = overlapsByStrips(box, limit, { listOf(body, other) }) { sub ->
            if (sub.axes.count { it != box.axes[0] } == 1) {
                strips++
                BoxRelation.UNKNOWN
            } else {
                boxes++
                if (found) BoxRelation.INSIDE else BoxRelation.OUTSIDE
            }
        }
        assertFalse(search(200, false))
        assertEquals(64, boxes)
        val firstBoxBudget = strips + 2 // One traversal of the tree and one combined box.
        assertFalse(search(firstBoxBudget - 1, true))
        assertTrue(search(firstBoxBudget, true))
    }

    @Test
    fun outsideAndRoundedStripsCannotEstablishOverlap() {
        val tiny = GeometryBox(List(3) { RealInterval(0.0, Double.MIN_VALUE) })
        assertFalse(overlapsByStrips(tiny, 100, { emptyList() }) { error("Zero-width strip") })
        val box = GeometryBox(List(3) { RealInterval(-1.0, 1.0) })
        var calls = 0
        val layer = BoundsNode("cube", listOf("size"), listOf(listOf(4, 4, .1)), emptyList())
        assertFalse(overlapsByStrips(box, 8, { listOf(layer) }) {
            calls++
            BoxRelation.OUTSIDE
        })
        assertEquals(7, calls)
    }
}
