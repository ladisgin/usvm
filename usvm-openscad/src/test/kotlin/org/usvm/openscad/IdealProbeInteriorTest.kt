package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IdealProbeInteriorTest {
    private fun group(op: String, vararg parts: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), parts.toList())

    private fun transform(op: String, v: List<Any>, body: BoundsNode) =
        BoundsNode(op, listOf(null), listOf(v), listOf(body))

    private val stock = BoundsNode("cube", listOf("size", "center"), listOf(16, true), emptyList())
    private val post = BoundsNode("cylinder", listOf("r", "h"), listOf(.2, 1), emptyList())
    private fun hull(z: Any, lastZ: Any = z, last: BoundsNode = post) = group("hull",
        transform("translate", listOf(-3, -3, z), post),
        transform("translate", listOf(-3, 3, z), post),
        transform("translate", listOf(3, -3, z), post),
        transform("translate", listOf(3, 3, lastZ), last),
    )

    private val xy = RealInterval(1.0, 1.5)
    private fun probe(lo: Double, hi: Double, x: RealInterval = xy) =
        IntervalGeometryCheck.Probe(GeometryBox(listOf(x, xy, RealInterval(lo, hi))), BoxRelation.INSIDE)

    private fun check(body: BoundsNode, query: IntervalGeometryCheck.Probe, budget: Int = 10000) =
        idealVolumeProbe(listOf(body), query, budget, emptyMap(), false)

    private fun separated(body: BoundsNode, query: IntervalGeometryCheck.Probe) {
        assertEquals(false, check(body, query.copy(partialOverlap = true)))
        assertEquals(true, check(body, query.copy(required = BoxRelation.OUTSIDE)))
        assertEquals(true, check(group("difference", stock, body), query))
    }

    private fun prism(height: Any, center: Boolean = false, twist: Int = 0): BoundsNode {
        val tile = BoundsNode("square", listOf("size"), listOf(listOf(4, 1.25)), emptyList())
        val next = transform("translate", listOf(0, 1.25), tile)
        return BoundsNode("linear_extrude", listOf("height", "center", "twist"),
            listOf(height, center, twist), listOf(tile, next))
    }

    @Test
    fun straightExtrusionCoversBothStripsRightUpToItsCap() {
        val p = probe(1.0, 2.0)
        fun cut(height: Any) = group("difference", stock, prism(height))
        separated(prism(1), p)
        separated(cut(2), p)
        assertEquals(true, check(prism(2), p))
        val between = AffineValue.input("h", RealInterval(Math.nextUp(1.0), Math.nextDown(2.0)))
        for (body in listOf(prism(between), cut(between))) {
            assertEquals(false, check(body, p))
            assertEquals(true, check(body, p.copy(partialOverlap = true)))
            assertEquals(false, check(body, p.copy(required = BoxRelation.OUTSIDE)))
        }
        assertNull(check(prism(2), probe(2.0, 2.0)))
        assertNull(check(prism(2, twist = 90), p))
        // A transform which changes Z discards the cap reference.
        assertNull(check(transform("rotate", listOf(90, 0, 0), prism(2)), p.copy(
            box = GeometryBox(listOf(xy, RealInterval(-2.0, -1.0), xy)))))
    }

    @Test
    fun translatedCenteredCapsKeepExactFaceCoordinates() {
        val p = probe(1.0, 2.0)
        fun shifted(z: Double) = transform("translate", listOf(0, 0, z), prism(1, center = true))
        assertEquals(true, check(shifted(1.5), p))
        for (z in listOf(Math.nextDown(1.5), Math.nextUp(1.5)))
            assertEquals(false, check(shifted(z), p))
        separated(shifted(.5), p)
        separated(shifted(2.5), p)
        val h = AffineValue.input("h", RealInterval(.5, 2.5))
        val splits = mutableListOf<IntervalSplitHint>()
        val mixed = group("difference", stock, prism(h))
        assertNull(idealVolumeProbe(listOf(mixed), p, 10000, emptyMap(), false, onSplit = splits::add))
        assertEquals(listOf(IntervalSplitHint("h", Math.nextDown(1.0), listOf(1.0, Math.nextDown(2.0), 2.0))), splits)
    }

    @Test
    fun bothSupportingPlanesExcludeOnlyTheInteriorOfTheOriginalProbe() {
        val query = probe(1.0, 2.0)
        separated(hull(0), query)
        separated(hull(2), query)
        val nested = group("hull", group("union", hull(2), hull(3)))
        separated(nested, query)
        assertNull(check(hull(2), probe(2.0, 2.0).copy(required = BoxRelation.OUTSIDE)))
        // Axes reaching the boundary still do not give eight strict octants.
        assertNull(check(hull(1), query))
    }

    @Test
    fun everyCylinderMustStayOnTheSameSideForAllInputs() {
        val query = probe(1.0, 2.0).copy(required = BoxRelation.OUTSIDE)
        assertNull(check(hull(2, 0), query))
        assertNull(check(hull(2, Math.nextDown(2.0)), query))
        assertNull(check(hull(2, AffineValue.input("z", RealInterval(1.9, 2.1))), query))
        assertNull(check(hull(2, last = transform("rotate", listOf(90, 0, 0), post)), query))
        val ball = BoundsNode("sphere", listOf("r"), listOf(1.9), emptyList())
        assertNull(check(group("hull", hull(2), ball), query))
    }

    @Test
    fun touchingCutsRespectTheOrderAndAllOtherOperands() {
        val query = probe(1.0, 2.0)
        val cut = group("difference", stock, hull(2))
        separated(group("difference", stock, cut), query)
        assertEquals(false, check(group("difference", stock, hull(2), stock), query))
        assertEquals(false, check(group("union", hull(2), stock), query.copy(required = BoxRelation.OUTSIDE)))
        // Earlier passes take 574 visits. The final exclusion needs
        // all 50 remaining visits, including the last cylinder endpoint.
        val overlap = query.copy(partialOverlap = true)
        assertNull(check(hull(2), overlap, budget = 623))
        assertEquals(false, check(hull(2), overlap, budget = 624))
    }

    @Test
    fun interruptionOfTheLastPassPreservesTheEarlierSplit() {
        val moving = hull(AffineValue.input("z", RealInterval(.9, 2.1)))
        val overlap = probe(1.0, 2.0).copy(partialOverlap = true)
        val splits = mutableListOf<IntervalSplitHint>()
        // Both faces now meet the envelope. The strict passes have
        // spent 1373 visits and recorded both crossings of the base.
        assertNull(idealVolumeProbe(listOf(moving), overlap, 1380, emptyMap(), false, onSplit = splits::add))
        val expected = IntervalSplitHint("z", Math.nextDown(1.0), listOf(1.0, Math.nextDown(2.0), 2.0))
        assertEquals(listOf(expected), splits)
    }

    @Test
    fun onlyTheSharedShiftKeepsTheTopAtZero() {
        val h = AffineValue.input("h", RealInterval(4.0, 6.0))
        fun shifted(height: AffineValue): BoundsNode {
            val cube = BoundsNode("cube", listOf("size"), listOf(listOf(4, 4, height)), emptyList())
            return transform("translate", listOf(0, 0, h.negated()), cube)
        }
        val below = probe(-1.0, 0.0)
        val above = probe(0.0, 1.0)
        val shared = shifted(h)
        assertEquals(true, check(shared, below))
        separated(shared, above)
        assertNull(check(shared, probe(-1.0, 0.0, RealInterval(0.0, 1.0))))
        assertNull(check(shared, probe(0.0, 0.0)))
        val independent = shifted(AffineValue.input("u", h.bounds))
        assertNull(check(independent, below))
        assertNull(check(independent, above.copy(required = BoxRelation.OUTSIDE)))
    }
}
