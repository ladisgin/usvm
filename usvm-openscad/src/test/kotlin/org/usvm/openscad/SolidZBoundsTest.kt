package org.usvm.openscad

import kotlin.test.Test
import org.usvm.approximation.RealInterval
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SolidZBoundsTest {
    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    @Test
    fun boundsEncloseAttainedEndPlanesOfSeparatedTranslatedSolids() {
        val height = RealInterval(4.0, 6.0)
        val cube = node("cube", "size" to listOf(1, 1, height), "center" to true)
        val cylinder = node("cylinder", "h" to height, "r" to 3, "\$fn" to 32)
        val raised = node("translate", "v" to listOf(1, 0, 10), children = listOf(cylinder))
        val (low, high) = assertNotNull(solidZBounds(listOf(node("union", children = listOf(raised, cube)))))
        assertTrue(low.lower in -3.001..-3.0 && low.upper in -2.0..-1.999)
        assertTrue(high.lower in 13.999..14.0 && high.upper in 16.0..16.001)
    }

    @Test
    fun rejectsCollapseUnknownTopologyAndAmbiguousRadii() {
        val lower = node("cube", "size" to 1)
        val touching = node("translate", "v" to listOf(1, 1, 1), children = listOf(lower))
        for (roots in listOf(listOf(lower, touching), listOf(node("cube", "size" to RealInterval(-1.0, 3.0))),
            listOf(node("translate", "v" to listOf(15000, 0, 0), children = listOf(lower))),
            listOf(node("cylinder", "r" to 5, "d" to 7, "\$fn" to 32)))) {
            assertNull(solidZBounds(roots))
        }
    }
}
