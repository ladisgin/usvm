package org.usvm.openscad

import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdealOffsetExtrusionTest {
    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun plate(size: Any, delta: Any, r: Any, center: Boolean = true): BoundsNode {
        val rectangle = node("square", "size" to size, "center" to center)
        val inset = node("offset", "delta" to delta, children = listOf(rectangle))
        val profile = node("offset", "r" to r, "\$fn" to 36, children = listOf(inset))
        return node("linear_extrude", "height" to 6, "twist" to 0, "center" to true, children = listOf(profile))
    }

    private fun probe(body: BoundsNode, x: Double, y: Double, relation: BoxRelation): Boolean? {
        val box = GeometryBox(listOf(x, y, 0.0).map { RealInterval(it - .01, it + .01) })
        return idealVolumeProbe(listOf(body), IntervalGeometryCheck.Probe(box, relation), 10000, emptyMap(), false)
    }

    @Test
    fun theWorstInsetMustFitEvenTheNarrowestRectangle() {
        val width = AffineValue.input("w", RealInterval(10.0, 13.0))
        val p = plate(listOf(width, 18), RealInterval(-3.0, -1.0), RealInterval(.5, 5.0))
        assertEquals(true, probe(p, -1.9, 5.9, BoxRelation.INSIDE))
        // At width 10, inset 3 and radius .5, the rim stops at X=2.5.
        // At width 13, inset 1 and radius 5, it reaches past X=7.
        for (x in listOf(2.7, 7.0)) {
            assertNull(probe(p, x, 0.0, BoxRelation.INSIDE))
            assertNull(probe(p, x, 0.0, BoxRelation.OUTSIDE))
        }
        assertEquals(true, probe(p, 12.0, 0.0, BoxRelation.OUTSIDE))
        val collapse = plate(listOf(RealInterval(5.0, 8.0), 10), -3, 4)
        assertNull(probe(collapse, 0.0, 0.0, BoxRelation.INSIDE))
    }

    @Test
    fun theCoreRemovesMaterialButTheRoundedRimCannotCertifySeparation() {
        val p = plate(10, -2, 4, center = false)
        val stock = node("cube", "size" to 30, "center" to true)
        val cut = node("difference", children = listOf(stock, p))
        assertEquals(true, probe(cut, 2.1, 7.9, BoxRelation.OUTSIDE))
        // X=11 lies beyond the original square but inside the expanded profile.
        assertNull(probe(cut, 11.0, 5.0, BoxRelation.INSIDE))
        assertEquals(true, probe(cut, 14.5, 5.0, BoxRelation.INSIDE))
        assertNull(probe(plate(10, -2, RealInterval(-4.0, 1.0)), 0.0, 0.0, BoxRelation.INSIDE))
    }

    @Test
    fun anOffsetCutterMustNotDisplaceTheFacesOfAThinWeb() {
        val stock = node("cube", "size" to 10)
        val cuts = (0..6).map { node("cube", "size" to listOf(9.99 - it, 10, 10)) }
        val profile = node("offset", "delta" to -1, children = listOf(node("square", "size" to 4)))
        val cutter = node("linear_extrude", "height" to 1, children = listOf(profile))
        for (order in listOf(cuts + cutter, listOf(cutter) + cuts)) {
            val web = node("difference", children = listOf(stock) + order)
            val result = JsonObject()
            assertEquals(true, idealVolume(listOf(web), 100000, result, emptyMap(), false))
            val box = result.getAsJsonObject("witnessBox")
            assertTrue(box.getAsJsonArray("min")[0].asDouble > 9.99)
            assertTrue(box.getAsJsonArray("max")[0].asDouble < 10)
        }
        assertEquals(true, idealVolume(listOf(cutter), 10000, JsonObject(), emptyMap(), false))
    }

    @Test
    fun eachOffsetAndItsSourceConsumeVisits() {
        val outer = List(3) { RealInterval(-10.0, 10.0) }
        var visits = 0
        val prism = requireNotNull(idealVolumeExtrusion(plate(10, -1, 1), outer) {
            if (++visits > 6) throw DiagramBudgetExceeded("offset visits")
        })
        assertEquals(3, visits)
        // The sweep check, two offsets and the square require four more visits.
        assertFailsWith<DiagramBudgetExceeded> {
            prism.classify(List(3) { RealInterval(-.1, .1) })
        }
    }
}
