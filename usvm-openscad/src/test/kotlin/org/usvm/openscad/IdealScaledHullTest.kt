package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdealScaledHullTest {
    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun at(x: Any, y: Any, r: Any = .2) =
        node("translate", "v" to listOf(x, y), children = listOf(node("circle", "r" to r)))

    private val rectangle = listOf(at(-4, 1), at(-4, 9), at(8, 1), at(8, 9))

    private fun body(
        circles: List<BoundsNode> = rectangle, scale: Any = listOf(.5, 1.5),
        delta: Any = -1, center: Boolean = false, height: Any = 8, twist: Any = 0,
    ): BoundsNode {
        val group = node("union", children = circles)
        val hull = node("hull", children = listOf(group))
        val inset = node("offset", "delta" to delta, children = listOf(node("union", children = listOf(hull))))
        return node("linear_extrude", "height" to height, "scale" to scale, "center" to center, "twist" to twist,
            children = listOf(inset))
    }

    private fun classify(n: BoundsNode, x: Double, y: Double, z: Double): BoxRelation? {
        val outer = List(3) { RealInterval(-32.0, 32.0) }
        val solid = scaledHullSweep(n, outer) {} ?: return null
        return solid.classify(listOf(x, y, z).map { RealInterval(it - .01, it + .01) })
    }

    @Test
    fun erodeBeforeStretchingEachAxisAboutTheOrigin() {
        // At mid-height the eroded centre rectangle is [-2.25,5.25] x [2.5,10].
        val n = body()
        assertEquals(BoxRelation.INSIDE, classify(n, 5.0, 9.5, 4.0))
        assertEquals(BoxRelation.UNKNOWN, classify(n, 5.0, 9.5, 1.0))
        assertEquals(BoxRelation.UNKNOWN, classify(n, 5.0, 9.5, 7.0))
        assertEquals(BoxRelation.UNKNOWN, classify(n, 5.25, 3.0, 4.0))
        assertEquals(BoxRelation.UNKNOWN, classify(n, .0, 2.5, 4.0))
        assertEquals(BoxRelation.INSIDE, classify(body(center = true), 5.0, 9.5, .0))
        assertEquals(BoxRelation.UNKNOWN, classify(body(center = true), .0, 4.0, 4.0))
    }

    @Test
    fun everyAdmissibleHeightScaleCenterAndErosionMustCoverTheProbe() {
        val moving = rectangle.dropLast(1) + at(AffineValue.input("x", RealInterval(5.0, 8.0)), 9)
        for (n in listOf(
            body(circles = moving), body(height = RealInterval(5.0, 8.0)),
            body(scale = listOf(RealInterval(.1, .5), 1.5)), body(delta = RealInterval(-3.0, -1.0)),
        )) {
            assertEquals(BoxRelation.INSIDE, classify(n, 1.0, 6.0, 4.0))
            assertEquals(BoxRelation.UNKNOWN, classify(n, 5.0, 9.5, 4.0))
        }
    }

    @Test
    fun independentExtremaDoNotProveTheMissingCorner() {
        val triangle = rectangle.dropLast(1) + at(0, 2)
        assertEquals(BoxRelation.UNKNOWN, classify(body(circles = triangle), 5.0, 9.5, 4.0))
        assertEquals(BoxRelation.UNKNOWN, classify(body(delta = -12), 1.0, 6.0, 4.0))
    }

    @Test
    fun ambiguousOrUnsupportedShapesAreNotCertified() {
        for (n in listOf(
            body(twist = 10), body(scale = listOf(0, 1)), body(scale = listOf(1, -1)),
            body(scale = listOf(1, RealInterval(-1.0, 1.0))), body(height = RealInterval(.0, 8.0)),
            body(delta = RealInterval(-1.0, 1.0)), body(circles = rectangle.dropLast(1) + at(8, 9, 0)),
            body(circles = rectangle.dropLast(1) + node("square", "size" to 3)),
        )) assertNotEquals(BoxRelation.INSIDE, classify(n, 1.0, 6.0, 4.0))
    }

    @Test
    fun materialOnBothSidesOfACutIsCheckedAgainstTheWholeTree() {
        val cut = node("translate", "v" to listOf(1, 2, 2), children = listOf(node("cube", "size" to 3)))
        val stock = node("difference", children = listOf(body(), cut))
        fun filled(x: Double): Boolean? {
            val box = GeometryBox(listOf(x, 4.0, 4.0).map { RealInterval(it - .01, it + .01) })
            val probe = IntervalGeometryCheck.Probe(box, BoxRelation.INSIDE)
            return idealVolumeProbe(listOf(stock), probe, 10000, emptyMap(), false)
        }
        assertEquals(true, filled(.9))
        assertNotEquals(true, filled(1.0))
        assertEquals(false, filled(1.1))
    }

    @Test
    fun extendingTheEdgesOfAnAcuteHullCanReachFarBeyondTheOffsetDistance() {
        val square = node("square", "size" to listOf(2, 4), "center" to true)
        val left = node("translate", "v" to listOf(20, 0), children = listOf(square))
        val point = node("polygon", "points" to listOf(listOf(28, 0), listOf(27, .1), listOf(27, -.1)))
        val outer = listOf(RealInterval(19.0, 28.0), RealInterval(-2.0, 2.0))
        fun expanded(member: BoundsNode): VolumeAxes? {
            val hull = node("hull", children = listOf(member, point))
            val offset = node("offset", "delta" to RealInterval(.5, 1.0), children = listOf(hull))
            return idealProfileEnvelope(offset, outer) {}
        }
        // The sides through (21,+/-2) and (28,0) are 2x +/- 7y = 56.
        // At offset 1 the two supporting lines meet at 28+sqrt(53)/2.
        val bounds = requireNotNull(expanded(left))
        assertTrue(bounds[0].upper >= 28 + kotlin.math.sqrt(53.0) / 2)
        assertTrue(bounds[0].lower <= 18.0 && bounds[0].lower > 0.0)
        assertTrue(bounds[1].lower <= -3.0 && bounds[1].upper >= 3.0)
        // A rectangle removed from the hull's operand is not an inner disk.
        assertNull(expanded(node("difference", children = listOf(left, left))))
    }

    @Test
    fun ignoringASpatialOffsetRequiresTheLegacyProfile() {
        val offset = node("offset", "r" to -1, children = listOf(node("sphere", "r" to 4)))
        val stock = node("cube", "size" to 8)
        val group = node("union", children = listOf(stock, offset))
        kotlin.test.assertFailsWith<UnsupportedOperationException> {
            idealVolume(listOf(group), 10000, com.google.gson.JsonObject(), emptyMap(), false)
        }
    }
}
