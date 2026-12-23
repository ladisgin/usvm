package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IdealHullAxesTest {
    private fun group(op: String, vararg parts: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), parts.toList())

    private fun transform(op: String, v: List<Any>, body: BoundsNode) =
        BoundsNode(op, listOf(null), listOf(v), listOf(body))

    private fun post(x: Any, y: Int, h: Any = 4) = transform("translate", listOf(x, y, 0),
        BoundsNode("cylinder", listOf("r", "h", "center"), listOf(.2, h, true), emptyList()))

    private val three = listOf(post(-3, -3), post(-3, 3), post(3, -3))
    private val last = post(3, 3)
    private fun hull(fourth: BoundsNode = last) = group("hull", *three.toTypedArray(), fourth)
    private val xy = RealInterval(1.0, 1.2)

    private fun probe(body: BoundsNode, z: RealInterval = xy, budget: Int = 10000): Boolean? {
        val query = IntervalGeometryCheck.Probe(GeometryBox(listOf(xy, xy, z)), BoxRelation.INSIDE)
        return idealVolumeProbe(listOf(body), query, budget, emptyMap(), false)
    }

    @Test
    fun nestedGroupsCarryEndpointsInTheHullFrame() {
        val inner = group("hull", *three.toTypedArray())
        val fourth = transform("mirror", listOf(0, 1, 0), post(RealInterval(2.9, 3.1), -3, RealInterval(3.0, 5.0)))
        val body = group("hull", group("color", inner), group("union", fourth))
        assertEquals(true, probe(body))
        assertEquals(true, probe(transform("translate", listOf(0, 0, -5), body), RealInterval(-6.2, -6.0)))
        assertEquals(false, probe(group("difference", body, hull())))
        assertEquals(false, probe(group("difference", hull(), body)))
    }

    @Test
    fun anEnvelopeOrAnIndividualCylinderIsNotTheWholeHull() {
        assertNull(probe(group("hull", *three.toTypedArray())))
        assertNull(probe(hull(post(3, 3, 0))))
        assertNull(probe(hull(group("difference", last, last))))
        assertNull(probe(hull(group("intersection", last, three.first()))))
        assertNull(probe(hull(group("minkowski", last, three.first()))))
        assertNull(probe(hull(transform("scale", listOf(0, 1, 1), last))))
        assertNull(probe(hull(group("background", last))))
    }

    @Test
    fun allValuationsMustClearTheProbeStrictly() {
        assertNull(probe(hull(), RealInterval(1.9, 2.0)))
        assertNull(probe(hull(post(RealInterval(-3.0, 3.0), 3))))
        assertNull(probe(hull(post(3, 3, RealInterval(1.0, 5.0)))))
        assertNull(probe(hull(), RealInterval(-2.0, -1.9)))
    }

    @Test
    fun onlySpareVisitsMayBeUsedToTransformAxisEndpoints() {
        // Compilation and the ordinary search cost 84. The second
        // pass needs 7 visits and 6 per post, including both maps.
        assertNull(probe(hull(), budget = 114))
        assertEquals(true, probe(hull(), budget = 115))
        // A later sibling is already enough in the ordinary pass.
        val stock = BoundsNode("cube", listOf("size"), listOf(4), emptyList())
        assertEquals(true, probe(group("union", hull(), stock), budget = 20))
    }
}
