package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IdealProbeZTest {
    private val t = AffineValue.input("t", RealInterval(4.0, 6.0))
    private val half = requireNotNull(AffineValue.of(.5))
    private val dz = t.linear("*", half, t.bounds * half.bounds, OrderFacts())
    private val near = RealInterval(.01, .1)

    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun cube(h: Any = t, centered: Boolean = true) =
        node("cube", "size" to listOf(16, 16, h), "center" to centered)

    private fun move(z: Any, body: BoundsNode) =
        node("translate", "v" to listOf(0, 0, z), children = listOf(body))

    private fun rotate(a: Any, body: BoundsNode) = node("rotate", "a" to a, children = listOf(body))

    private fun probe(z: RealInterval = near, x: RealInterval = near, y: RealInterval = near) =
        IntervalGeometryCheck.Probe(GeometryBox(listOf(x, y, z)), BoxRelation.INSIDE)

    private fun volume(body: BoundsNode, query: IntervalGeometryCheck.Probe = probe()) =
        idealVolumeProbe(listOf(body), query, 10000, emptyMap(), false)

    @Test
    fun identicalRangesAreNotAnIdentityOfInputs() {
        val u = AffineValue.input("u", t.bounds)
        val below = probe(RealInterval(-.1, -.01))
        // The lower cap is fixed at zero only for the shared variable.
        for (a in listOf(31, listOf(0, 0, 31), listOf(0, 0, t))) {
            val shared = move(dz, rotate(a, cube()))
            assertEquals(true, volume(shared))
            assertEquals(false, volume(shared, below))
            val independent = move(dz, rotate(a, cube(u)))
            assertNull(volume(independent))
            assertNull(volume(independent, below))
        }
    }

    @Test
    fun theUpperCapOfAnUncenteredCubeStillRequiresBothOtherAxesAndTheWholeCsg() {
        val body = move(t.negated(), move(1, cube(centered = false)))
        val box = probe(RealInterval(.92, .98))
        assertEquals(true, volume(body, box))
        assertEquals(false, volume(body, probe(RealInterval(1.01, 1.1))))
        assertEquals(false, volume(body, probe(RealInterval(.92, .98), x = RealInterval(-.1, -.01))))
        val stock = node("cube", "size" to 3)
        assertEquals(false, volume(node("difference", children = listOf(stock, body)), box))
        assertEquals(true, volume(node("intersection", children = listOf(stock, body)), box))
    }

    @Test
    fun aRotationMixingAxesMustDiscardTheEnclosingTranslation() {
        // The varying dimension now lies along X or Y. At distance 2.5
        // from the rotation axis, t=4 misses and t=6 covers the probe.
        val side = RealInterval(2.45, 2.55)
        assertNull(volume(move(dz, rotate(listOf(90, 0, 0), cube())), probe(y = side)))
        assertNull(volume(move(dz, rotate(listOf(0, 90, 0), cube())), probe(x = side)))
        // A scale of 1.5 puts the true lower face at -t/4.
        val scaled = node("scale", "v" to listOf(1, 1, 1.5), children = listOf(cube()))
        assertNull(volume(move(dz, scaled), probe(RealInterval(-1.3, -1.2))))
    }

    @Test
    fun refiningAnIntersectionMustNotConsumeTheBudgetOfItsSibling() {
        // The ordinary proof skips the second intersection operand because
        // the first one is undecided. Refining prematurely costs one visit.
        val first = node("intersection", children = listOf(move(dz, cube()), node("cube", "size" to 1)))
        val stock = node("color", "c" to "red", children = listOf(node("cube", "size" to 4)))
        val xy = RealInterval(2.0, 2.1)
        val check = IdealSpatialContract("contains_box", probe(x = xy, y = xy))
        val result = idealSpatialObservation(listOf(first, stock), check, 13)
        assertEquals("satisfied", result["relation"].asString)

        // Three nodes to compile and 35 three-node visits exhaust 108.
        // An interrupted optional pass must still allow interval splitting.
        val roots = listOf(move(dz, cube()))
        assertNull(idealVolumeProbe(roots, probe(), 109, emptyMap(), false))
        assertEquals(true, idealVolumeProbe(roots, probe(), 111, emptyMap(), false))
    }

    @Test
    fun aThinLayerDecidesBothOverlapContractsOnTheSimplePath() {
        val body = move(dz, rotate(31, cube()))
        val layer = probe(RealInterval(-.499, .001))
        fun check(query: IntervalGeometryCheck.Probe, kind: String, limit: Int) =
            idealSpatialObservation(listOf(body), IdealSpatialContract(kind, query), limit)["relation"].asString
        val overlap = layer.copy(partialOverlap = true)
        val disjoint = layer.copy(required = BoxRelation.OUTSIDE)
        assertEquals("satisfied", check(overlap, "intersects_box", 1000))
        assertEquals("violated", check(disjoint, "disjoint_box", 1000))
        assertEquals("undetermined", check(overlap, "intersects_box", 24))
        assertEquals("undetermined", check(disjoint, "disjoint_box", 24))
    }

    @Test
    fun simpleTreesCanUseOnlyTheSpareBudgetForARefinement() {
        val body = move(dz, rotate(listOf(0, 0, 31), cube()))
        val check = IdealSpatialContract("contains_box", probe())
        fun answer(limit: Int) = idealSpatialObservation(listOf(body), check, limit)["relation"].asString
        assertEquals("satisfied", answer(100))
        assertEquals("undetermined", answer(3))
        // Seven guarded passes cost 21 visits. Five more permit compilation
        // of the synthetic root and the tree, but no complete second proof.
        assertEquals("undetermined", answer(26))
        val cut = move(dz, cube(AffineValue.input("u", t.bounds)))
        assertEquals("undetermined", idealSpatialObservation(listOf(cut), check, 1000)["relation"].asString)
    }
}
