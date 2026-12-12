package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RevolutionProbeTest {
    private fun shape(op: String, vararg args: Pair<String?, Any?>, child: BoundsNode? = null) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, listOfNotNull(child))

    private fun box(x: Double, y: Double, z: Double) =
        GeometryBox(listOf(x, y, z).map { RealInterval(it, it + 0.01) })

    private val remote = box(20.0, 20.0, 20.0)
    private val x = RealInterval(1.0, 2.0)
    private val variable = shape("cylinder", "h" to 1, "r" to 1, "\$fn" to RealInterval(10.99, 12.01))
    private val cone = shape("cylinder", "h" to 1, "r1" to x, "r2" to 0, "\$fn" to 16)
    private val translated = shape("translate", null to listOf(2, 0), child = shape("square", null to x))
    private val sweep = shape("rotate_extrude", "\$fn" to 12, child = translated)

    @Test
    fun disjointAcrossAllFacetCountsAndAngles() {
        val sector = shape("rotate_extrude", "angle" to x, "\$fn" to 12, "\$fa" to 12, "\$fs" to 2,
            child = shape("translate", null to listOf(2, 0), child = shape("square")))
        for (node in listOf(variable, cone, sweep, sector)) {
            assertTrue(outsideRevolution(node, remote))
            assertTrue(outsideRevolution(node, box(0.0, 0.0, -1.0)))
            assertTrue(outsideRevolution(node, box(0.0, -5.0, 0.0)))
            assertFalse(outsideRevolution(node, box(0.0, 0.0, 0.0)))
        }
    }

    @Test
    fun strictGapsAndParameterExtremes() {
        assertFalse(outsideRevolution(variable, box(1.01, 0.0, 0.0)))
        assertFalse(outsideRevolution(cone, box(-2.0, 0.0, 0.0)))
        assertFalse(outsideRevolution(cone, box(0.0, 0.0, 1.0)))
        assertTrue(outsideRevolution(cone, box(2.1, 0.0, 0.0)))
        assertFalse(outsideRevolution(sweep, box(4.0, 0.0, 2.0)))
        assertTrue(outsideRevolution(sweep, box(4.1, 0.0, 1.0)))
        val centered = shape("cylinder", "h" to x, "r1" to 0, "r2" to 1, "center" to true, "\$fn" to 16)
        assertFalse(outsideRevolution(centered, box(0.0, 0.0, -1.0)))
        assertTrue(outsideRevolution(centered, box(0.0, 0.0, 1.1)))
    }

    @Test
    fun ambiguousOrDegenerateInputsCannotProveSeparation() {
        val bad = listOf(
            shape("cylinder", "r" to 1, "r2" to 1, "\$fn" to 12),
            shape("cylinder", "r" to 1, "r" to 1, "\$fn" to 12),
            shape("cylinder", "r1" to x, "r2" to RealInterval(0.0, 1.0), "\$fn" to 12),
            shape("cylinder", "r" to 1, "\$fn" to RealInterval(2.0, 5.0)),
            shape("cylinder", "r" to 0, "\$fn" to 12),
            shape("cylinder", "r" to Double.NaN, "\$fn" to 12),
            shape("rotate_extrude", null to 30, "\$fn" to 12, child = translated),
            shape("rotate_extrude", "angle" to RealInterval(0.0, 2.0), "\$fn" to 12, child = translated),
            sweep.copy(children = listOf(translated, translated)),
            sweep.copy(children = listOf(translated.copy(values = listOf(listOf(-1, 0))))),
            sweep.copy(children = listOf(translated.copy(children = listOf(shape("cube"))))),
        )
        for (node in bad) assertFalse(outsideRevolution(node, remote), node.toString())
        assertFalse(outsideRevolution(variable, remote.copy(distortion = 5.0)))
    }
}
