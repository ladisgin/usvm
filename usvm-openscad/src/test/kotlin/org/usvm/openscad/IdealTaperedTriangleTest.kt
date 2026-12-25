package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class IdealTaperedTriangleTest {
    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun triangle(width: Any = 8) = listOf(listOf(0, 0), listOf(width, 0), listOf(0, 8))

    private fun sweep(
        scale: Any, height: Any = 8, center: Boolean = false, twist: Any = 0,
        points: List<*> = triangle(), paths: List<*>? = null,
    ): BoundsNode {
        val profile = if (paths == null) node("polygon", "points" to points)
            else node("polygon", "points" to points, "paths" to paths)
        return node("linear_extrude", "height" to height, "center" to center, "scale" to scale,
            "twist" to twist, children = listOf(profile))
    }

    private fun classify(body: BoundsNode, x: Double, y: Double, z: Double): BoxRelation? {
        val base = idealProfileEnvelope(body.children.single(), null) {} ?: return null
        val outer = idealProfileEnvelope(body, base) {} ?: return null
        val solid = idealVolumeExtrusion(body, outer) {} ?: return null
        return solid.classify(listOf(x, y, z).map { RealInterval(it - .01, it + .01) })
    }

    @Test
    fun movingTrianglesInEitherWindingHaveACommonInterior() {
        val points = triangle(AffineValue.input("width", RealInterval(7.0, 9.0)))
        for (vertices in listOf(points, points.reversed())) {
            for (scale in listOf(0, 1)) {
                val body = sweep(scale, RealInterval(8.0, 10.0), center = true, points = vertices)
                assertEquals(BoxRelation.INSIDE, classify(body, .5, .5, 0.0))
                // The probe crosses the top cap at height 8 but stays below it at height 10.
                assertNotEquals(BoxRelation.INSIDE, classify(body, .1, .1, 4.0))
            }
        }
    }

    @Test
    fun theSectionScalesAboutTheOriginAtTheActualProbeHeight() {
        // At z=4 the hypotenuse is x+y=4, 6 or 12 respectively.
        val pyramid = sweep(0)
        assertEquals(BoxRelation.INSIDE, classify(pyramid, 1.0, 2.0, 4.0))
        assertEquals(BoxRelation.UNKNOWN, classify(pyramid, 2.0, 2.0, 4.0))
        assertNotEquals(BoxRelation.INSIDE, classify(pyramid, 2.0, 2.0, 6.0))
        assertNotEquals(BoxRelation.INSIDE, classify(pyramid, 0.0, 0.0, 8.0))
        assertEquals(BoxRelation.INSIDE, classify(sweep(.5), 2.0, 3.0, 4.0))
        assertNotEquals(BoxRelation.INSIDE, classify(sweep(.5), 3.0, 4.0, 4.0))
        assertEquals(BoxRelation.INSIDE, classify(sweep(2), 5.0, 5.0, 4.0))
    }

    @Test
    fun theNarrowestProfileAndPossibleCollapseBothMatter() {
        for (width in listOf(RealInterval(1.0, 8.0), RealInterval(-8.0, 8.0))) {
            val body = sweep(0, points = triangle(width))
            assertNotEquals(BoxRelation.INSIDE, classify(body, 1.0, 1.0, 2.0))
        }
        // The probe fits the base, but at the shortest height the taper excludes it.
        assertNotEquals(BoxRelation.INSIDE, classify(sweep(0, RealInterval(4.0, 12.0)), 1.5, 1.5, 3.0))
    }

    @Test
    fun aTaperCertificateDoesNotApplyToOtherSweeps() {
        for (body in listOf(
            sweep(0, twist = 90), sweep(0, paths = listOf(listOf(0, 1, 2))),
            sweep(listOf(0, 1)), sweep(-1), sweep(0, height = 0),
        )) assertNotEquals(BoxRelation.INSIDE, classify(body, .5, .5, 1.0))
    }

    @Test
    fun aPyramidUsedAsACutterRemovesOnlyTheProvedSection() {
        val stock = node("cube", "size" to 8)
        val cut = node("difference", children = listOf(stock, sweep(0)))
        fun removed(x: Double, y: Double): Boolean? {
            val box = GeometryBox(listOf(x, y, 4.0).map { RealInterval(it - .01, it + .01) })
            val probe = IntervalGeometryCheck.Probe(box, BoxRelation.OUTSIDE)
            return idealVolumeProbe(listOf(cut), probe, 10000, emptyMap(), false)
        }
        assertEquals(true, removed(1.0, 2.0))
        assertNotEquals(true, removed(2.0, 2.0))
        assertNotEquals(true, removed(3.0, 3.0))
    }
}
