package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class IdealVolumeExtrusionTest {
    private fun node(
        op: String, vararg args: Pair<String, Any?>, children: List<BoundsNode> = emptyList(),
    ) = BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun disk(fn: Int = 20) = node("circle", "d" to 32, "\$fn" to fn)
    private fun shifted(x: Any, shape: BoundsNode) =
        node("translate", "v" to listOf(x, 0), children = listOf(shape))

    private val bounds = listOf(RealInterval(-20.0, 20.0), RealInterval(-20.0, 20.0), RealInterval(-10.0, 10.0))

    private fun body(vararg args: Pair<String, Any?>, profile: BoundsNode) =
        node("linear_extrude", *args, children = listOf(profile))

    private fun prism(profile: BoundsNode, vararg args: Pair<String, Any?>) =
        requireNotNull(idealVolumeExtrusion(body(*args, profile = profile), bounds) {})

    private fun probe(x: Double, y: Double, z: Double) = listOf(x, y, z).map { RealInterval(it - .02, it + .02) }

    @Test
    fun theWholeBoxAvoidsEveryMovingCutAndBothCaps() {
        val mask = shifted(RealInterval(1.0, 3.0), node("square", "size" to 2, "center" to true))
        val parts = node("difference", children = listOf(disk(), mask))
        val extrusion = prism(parts, "height" to RealInterval(4.0, 6.0), "center" to true)
        assertEquals(BoxRelation.INSIDE, extrusion.classify(probe(14.0, 0.0, 1.0)))
        assertEquals(BoxRelation.UNKNOWN, extrusion.classify(probe(3.5, 0.0, 1.0)))
        assertEquals(BoxRelation.UNKNOWN, extrusion.classify(probe(14.0, 0.0, 2.5)))
        assertEquals(BoxRelation.OUTSIDE, extrusion.classify(probe(14.0, 0.0, 3.1)))
        // At x=-14 the circumscribed circle covers the probe but the triangle does not.
        assertEquals(BoxRelation.UNKNOWN, prism(disk(3)).classify(probe(-14.0, 0.0, 1.0)))
    }

    @Test
    fun twistedComponentsHaveSeparateEnvelopesButAHullDoesNot() {
        val tile = node("square", "size" to 1, "center" to true)
        fun profile(op: String) = node(op, children = listOf(shifted(-12, tile), shifted(12, tile)))
        val p = probe(0.0, 0.0, 1.0)
        val arc = prism(profile("union"), "twist" to RealInterval(-10.0, 10.0))
        assertEquals(BoxRelation.OUTSIDE, arc.classify(p))
        assertEquals(BoxRelation.UNKNOWN, prism(profile("hull"), "twist" to -10).classify(p))
        // The middle of a half turn can reach the Y axis even though neither end does.
        val halfTurn = prism(profile("union"), "twist" to 180)
        assertEquals(BoxRelation.UNKNOWN, halfTurn.classify(probe(0.0, 12.0, 1.0)))
        assertEquals(BoxRelation.INSIDE, prism(shifted(-1, tile)).classify(probe(-1.0, 0.0, 1.0)))
    }

    @Test
    fun aSeparatingEdgeMustSupportEveryVertexAndEveryProfile() {
        val triangle = listOf(listOf(0, 0), listOf(2, 0), listOf(0, 2))
        val diagonal = probe(1.1, 1.1, 1.0)
        for (points in listOf(triangle, triangle.reversed())) {
            val profile = node("polygon", "points" to points)
            assertEquals(BoxRelation.OUTSIDE, prism(profile).classify(diagonal))
            assertEquals(BoxRelation.UNKNOWN, prism(profile).classify(probe(1.0, 1.0, 1.0)))
            assertEquals(BoxRelation.UNKNOWN, prism(profile, "twist" to 90).classify(diagonal))
            val joined = node("union", children = listOf(profile, node("square", "size" to 2)))
            assertEquals(BoxRelation.INSIDE, prism(joined).classify(diagonal))
        }
        val concave = listOf(listOf(0, 0), listOf(3, 0), listOf(1, 1), listOf(0, 3))
        val nearArm = probe(.2, 2.1, 1.0)
        assertEquals(BoxRelation.UNKNOWN, prism(node("polygon", "points" to concave)).classify(nearArm))
    }

    @Test
    fun aKernelPointMustHaveWindingExactlyOne() {
        val fan = listOf(listOf(-2, -2), listOf(2, -2), listOf(2, 2), listOf(0, 1), listOf(-2, 2))
        val star = listOf(listOf(0, 3), listOf(-2, -3), listOf(3, 1), listOf(-3, 1), listOf(2, -3))
        fun inside(points: List<*>) = prism(node("polygon", "points" to points)).classify(probe(0.0, 0.0, 1.0))
        assertEquals(BoxRelation.INSIDE, inside(fan))
        assertEquals(BoxRelation.INSIDE, inside(fan.reversed()))
        assertEquals(BoxRelation.UNKNOWN, inside(star))
        assertEquals(BoxRelation.UNKNOWN, inside(fan + fan))
        assertEquals(BoxRelation.UNKNOWN, inside(fan + listOf(fan[0])))
    }

    @Test
    fun unsupportedProfilesAndIncompleteBoundsDoNotCertify() {
        assertNull(idealVolumeExtrusion(body(profile = disk()), null) {})
        assertNull(idealVolumeExtrusion(body("height" to null, profile = disk()), bounds) {})
        assertNull(idealVolumeExtrusion(body(profile = node("square", "size" to null)), bounds) {})
        assertNull(idealVolumeExtrusion(body(profile = node("circle", "r" to null)), bounds) {})
        assertNull(idealVolumeExtrusion(body("scale" to .5, profile = disk()), bounds) {})
        val missing = node("difference", children = listOf(disk(), node("text", "text" to "X")))
        assertNull(idealVolumeExtrusion(body(profile = missing), bounds) {})
        assertFailsWith<DiagramBudgetExceeded> {
            idealVolumeExtrusion(body(profile = disk()), bounds) { throw DiagramBudgetExceeded("profile budget") }
        }
    }
}
