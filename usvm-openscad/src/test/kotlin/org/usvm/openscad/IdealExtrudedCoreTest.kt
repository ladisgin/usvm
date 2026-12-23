package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class IdealExtrudedCoreTest {
    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun sum(vararg parts: BoundsNode) = node("minkowski", children = parts.toList())
    private fun wrap(part: BoundsNode) = node("union", children = listOf(part))
    private fun prism(profile: BoundsNode, h: Any = 2, center: Boolean = false, vararg extra: Pair<String, Any>) =
        node("linear_extrude", "height" to h, "center" to center, *extra, children = listOf(profile))

    private val square = node("square", "size" to 2, "center" to true)
    private val circle = node("circle", "r" to 1, "\$fn" to 16)
    private val ball = node("sphere", "r" to 1, "\$fn" to 16)
    private val cylinder = node("cylinder", "r" to 1, "h" to 2, "center" to true, "\$fn" to 16)

    private fun probe(
        body: BoundsNode, x: Double, y: Double, z: Double, relation: BoxRelation = BoxRelation.INSIDE,
    ): Boolean? {
        val box = GeometryBox(listOf(x, y, z).map { RealInterval(it - .01, it) })
        return idealVolumeProbe(listOf(body), IntervalGeometryCheck.Probe(box, relation), 50000, emptyMap(), false)
    }

    @Test
    fun bothSummandOrdersAndIndependentPlanarAndAxialCentering() {
        for (profile in listOf(square, sum(square, circle), sum(wrap(circle), wrap(square)))) {
            val stock = wrap(prism(wrap(profile)))
            for (body in listOf(sum(stock, ball), sum(ball, stock))) {
                // The prism extends from Z=0 to 2. Only the sphere reaches beyond both faces.
                assertEquals(true, probe(body, -1.5, 0.0, 2.5))
                assertEquals(false, probe(body, -1.5, 0.0, 2.5, BoxRelation.OUTSIDE))
            }
        }
        val uncentered = node("square", "size" to listOf(2, 3))
        val body = sum(cylinder, prism(uncentered, center = true))
        assertEquals(true, probe(body, 2.6, 1.5, -1.5))
        assertNull(probe(body, 2.6, 1.5, 2.0)) // The probe touches the upper cap.
    }

    @Test
    fun exteriorOfTheCoreSumCannotProveAbsenceFromTheRoundedProfile() {
        val body = sum(prism(sum(square, circle)), ball)
        // X=2.5 is beyond the core plus sphere, but within the two rounded layers.
        assertNotEquals(true, probe(body, 2.5, 0.0, 1.0, BoxRelation.OUTSIDE))
        assertNotEquals(false, probe(body, 2.5, 0.0, 1.0))
    }

    @Test
    fun bothMovingFacesMustCoverTheProbeAtEveryInput() {
        val span = RealInterval(2.0, 4.0)
        val moving = node("square", "size" to listOf(span, 2), "center" to true)
        val body = sum(prism(moving, span, true), ball)
        assertEquals(true, probe(body, 1.5, 0.0, -1.5))
        for (relation in listOf(BoxRelation.INSIDE, BoxRelation.OUTSIDE)) {
            assertNull(probe(body, 2.5, 0.0, 0.0, relation))
            assertNull(probe(body, 0.0, 0.0, -2.5, relation))
        }
    }

    @Test
    fun aDisplacedOrAdditionalSummandCanRemoveTheOrigin() {
        val disk = node("translate", "v" to listOf(6, 0), children = listOf(circle))
        val extra = node("translate", "v" to listOf(6, 0, 0), children = listOf(ball))
        for (body in listOf(sum(prism(sum(square, disk)), ball), sum(prism(sum(square, circle, disk)), ball),
            sum(prism(square), ball, extra))) {
            assertNotEquals(true, probe(body, -1.5, 0.0, 1.0))
        }
    }

    @Test
    fun theOptionalSumProofUsesOnlySpareVisits() {
        val body = sum(prism(sum(square, circle)), ball)
        val p = GeometryBox(listOf(RealInterval(1.4, 1.5), RealInterval(0.0, .1), RealInterval(.9, 1.0)))
        val query = IntervalGeometryCheck.Probe(p, BoxRelation.INSIDE)
        fun check(budget: Int) = idealVolumeProbe(listOf(body), query, budget, emptyMap(), false)
        // The ordinary search costs 81 visits. The additional check needs
        // five for the tree, four for the prism and 24 for the sphere.
        assertNull(check(113))
        assertEquals(true, check(114))
        val stock = node("cube", "size" to 6, "center" to true)
        assertEquals(true, idealVolumeProbe(listOf(body, stock), query, 15, emptyMap(), false))
    }

    @Test
    fun aTaperedTwistedOrDegenerateStockCannotUseTheFullPrism() {
        val strip = node("square", "size" to listOf(6, 1))
        val vanishing = node("square", "size" to listOf(RealInterval(0.0, 6.0), 1))
        for (stock in listOf(prism(strip, 4, false, "scale" to .1),
            prism(strip, 4, false, "twist" to 90, "slices" to 8), prism(vanishing, 4))) {
            assertNotEquals(true, probe(sum(stock, ball), 6.5, .5, 3.8))
        }
    }
}
