package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdealCoaxialTest {
    private fun prism(d: Any = 8, h: Any = 7, n: Int = 50) =
        BoundsNode("cylinder", listOf("d", "h", "center", "\$fn"), listOf(d, h, true, n), emptyList())

    private fun group(op: String, vararg nodes: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), nodes.toList())

    private fun place(op: String, v: Any, child: BoundsNode) =
        BoundsNode(op, listOf(null), listOf(v), listOf(child))

    private fun rotate(a: Any, pin: BoundsNode = prism()) = place("rotate", listOf(0, 0, a), pin)

    private val stock = BoundsNode("cube", listOf("size", "center"), listOf(12, true), emptyList())

    private fun check(pin: BoundsNode, hole: BoundsNode, vararg cuts: BoundsNode) =
        idealSpatialObservation(listOf(group("intersection", pin, group("difference", stock, hole, *cuts))),
            IdealSpatialContract("empty", null), 150000)

    @Test
    fun exactContactAndTheClosedSectorUseDifferentBounds() {
        for (angle in listOf(0, 36, -36, 360))
            assertEquals("coaxial_prism_containment", check(rotate(angle), prism())["emptyProof"].asString)
        // 7.2 is not an exact period in binary64. No snapping to a boundary.
        for (angle in listOf(7.2, Math.nextUp(36.0), RealInterval(0.0, .01)))
            assertFalse(check(rotate(angle), prism()).has("emptyProof"))
        assertTrue(check(rotate(RealInterval(0.0, 7.2)), prism(RealInterval(8.016, 8.2))).has("emptyProof"))
        assertTrue(check(rotate(RealInterval(.1, .3)), prism(8.005)).has("emptyProof"))
        assertFalse(check(rotate(RealInterval(.1, 7.1)), prism(8.005)).has("emptyProof"))
    }

    @Test
    fun containmentRequiresTheEntireCutterAndExactPlacement() {
        val pin = rotate(0)
        for (hole in listOf(
            prism(h = Math.nextDown(7.0)), prism(d = Math.nextDown(8.0)), prism(n = 51),
            group("difference", prism(), prism(2)),
            place("translate", listOf(1e-18, 0, 0), prism()),
            place("translate", listOf(0, 0, 1e-18), prism()),
            place("mirror", listOf(1, 0, 0), prism()),
            place("rotate", listOf(1, 0, 0), prism()),
            place("scale", listOf(1, .99, 1), prism()),
            group("union", stock, prism()),
        )) assertFalse(check(pin, hole).has("emptyProof"), hole.toString())
        val shifted = place("translate", listOf(2, 0, 0), prism())
        assertFalse(check(rotate(90, shifted), shifted).has("emptyProof"))
        assertFalse(check(group("union", pin, stock), prism()).has("emptyProof"))
    }

    @Test
    fun everyDirectCutCanCertifyContainmentRegardlessOfOrder() {
        for ((first, second) in listOf(6 to 8.2, 8.2 to 6)) {
            val result = check(rotate(0), prism(first), prism(second))
            assertEquals("coaxial_prism_containment", result["emptyProof"].asString)
        }
    }

    @Test
    fun aCommonBoxMustSurviveTheOtherCutsOnBothSides() {
        fun mirror(node: BoundsNode) = place("mirror", listOf(1, 0, 0), node)
        val moving = rotate(RealInterval(2.0, 5.2), group("difference", prism(), prism(2)))
        val hole = group("difference", prism())
        for (reflected in listOf(false, true)) {
            val pin = if (reflected) mirror(moving) else moving
            val bore = if (reflected) mirror(hole) else hole
            val result = check(pin, bore)
            assertEquals("violated", result["relation"].asString)
            val box = result["witnessBox"].asJsonObject
            val low = box["min"].asJsonArray
            val high = box["max"].asJsonArray
            assertTrue((0..2).all { low[it].asDouble < high[it].asDouble })
            assertEquals(reflected, high[0].asDouble < 0)
            assertFalse(check(pin, bore, stock).has("witnessBox"))
        }
        assertFalse(check(rotate(3.6, group("difference", prism(), stock)), hole).has("witnessBox"))
    }

    @Test
    fun deferFacetRefinementUntilAfterACheapLateWitness() {
        val probe = IntervalGeometryCheck.Probe(GeometryBox(listOf(RealInterval(-.1, .1),
            RealInterval(-.1, .1), RealInterval(.4, .6))), BoxRelation.INSIDE)
        val first = rotate(1, prism(d = 2, h = 1, n = 256))
        assertEquals(true, idealVolumeProbe(listOf(first, stock), probe, 20, emptyMap(), false))
        val nearVertex = GeometryBox(listOf(RealInterval(.029, .031), RealInterval(-.001, .001),
            RealInterval(.25, .75)))
        val contract = IdealSpatialContract("contains_box", IntervalGeometryCheck.Probe(nearVertex, BoxRelation.INSIDE))
        val roots = listOf(rotate(0, prism(d = .06, h = 2, n = 256)), stock)
        assertEquals("satisfied", idealSpatialObservation(roots, contract, 300)["relation"].asString)
    }

    @Test
    fun preserveTheOriginalWitnessSearchForAPartialDepthCut() {
        val plate = stock.copy(values = listOf(8, true))
        val body = group("intersection", prism(8, 8, 256), group("difference", plate, prism(5, 4, 256)))
        val result = idealSpatialObservation(listOf(body), IdealSpatialContract("nonempty", null), 100)
        assertTrue(result.has("witnessBox"))
    }

    @Test
    fun sharedAngleAlsoReachesStandaloneCylindersAndStopsAtOtherMaps() {
        val box = GeometryBox(listOf(RealInterval(3.987, 3.989), RealInterval(.25, .252), RealInterval(-.5, .5)))
        val contract = IdealSpatialContract("contains_box", IntervalGeometryCheck.Probe(box, BoxRelation.INSIDE))
        val angle = RealInterval(3.5, 3.7)
        fun relation(pin: BoundsNode) =
            idealSpatialObservation(listOf(rotate(angle, pin)), contract, 150000)["relation"].asString
        assertEquals("satisfied", relation(prism()))
        assertEquals("violated", relation(place("translate", listOf(-1, 0, 0), prism())))
        assertEquals("violated", relation(prism(h = .1)))
    }
}
