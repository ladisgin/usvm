package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IdealZeroMirrorTest {
    private fun group(op: String, vararg parts: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), parts.toList())
    private fun transform(op: String, v: Any?, child: BoundsNode) =
        BoundsNode(op, listOf("v"), listOf(v), listOf(child))

    private val cube = BoundsNode("cube", listOf("size"), listOf(2), emptyList())
    private fun mirror(child: BoundsNode, v: Any? = listOf(0, 0, 0)) = transform("mirror", v, child)
    private fun shift(x: Int, child: BoundsNode) = transform("translate", listOf(x, 0, 0), child)

    private fun volume(body: BoundsNode, kind: String = "nonempty") =
        idealSpatialObservation(listOf(body), IdealSpatialContract(kind, null), 10000)

    private fun probe(body: BoundsNode, x: Double, relation: BoxRelation = BoxRelation.INSIDE): Boolean? {
        val box = GeometryBox(listOf(x, 1.0, 1.0).map { RealInterval(it - .1, it + .1) })
        return idealVolumeProbe(listOf(body), IntervalGeometryCheck.Probe(box, relation), 10000, emptyMap(), false)
    }

    @Test
    fun anIndependentSiblingStillProvesMaterialThroughAnOuterTransform() {
        for (v in listOf(listOf(0, 0, 0), listOf(0, -0.0), listOf(0, RealInterval(0.0, 0.0), 0))) {
            val body = mirror(group("union", mirror(cube, v), shift(4, cube)), listOf(1, 0, 0))
            val result = volume(body)
            assertEquals("satisfied", result["relation"].asString)
            val box = result.getAsJsonObject("witnessBox")
            val lo = box.getAsJsonArray("min")[0].asDouble
            val hi = box.getAsJsonArray("max")[0].asDouble
            assertTrue(-6.0 < lo && lo < hi && hi < -4.0)
            assertEquals("violated", volume(body, "empty")["relation"].asString)
            assertEquals(true, probe(body, -5.0))
            assertEquals(false, probe(body, -5.0, BoxRelation.OUTSIDE))
            // Neither the reflected stock nor its old bounding box can
            // certify separation from the unknown operand.
            assertFailsWith<UnsupportedOperationException> { probe(body, 12.0, BoxRelation.OUTSIDE) }
        }
    }

    @Test
    fun zeroNormalSuppliesNeitherMaterialNorAnEmptyCutter() {
        val hidden = mirror(cube)
        val bodies = listOf(hidden, group("intersection", cube, hidden), group("difference", hidden, shift(4, cube)),
            group("difference", cube, mirror(shift(4, cube))), group("minkowski", hidden, cube))
        for (body in bodies) {
            val error = assertFailsWith<UnsupportedOperationException> { volume(body) }
            assertEquals("Ideal volume: possibly zero mirror normal", error.message)
            assertFailsWith<UnsupportedOperationException> { probe(body, 1.0) }
        }
    }

    @Test
    fun aHiddenCylinderDoesNotContributeAnAxisToTheHull() {
        fun post(x: Int, y: Int) = transform("translate", listOf(x, y, 0),
            BoundsNode("cylinder", listOf("r", "h"), listOf(.1, 2), emptyList()))
        fun hull(last: BoundsNode) = group("hull", post(-3, -3), post(-3, 3), post(3, -3), last)
        val last = post(3, 3)
        assertEquals(true, probe(hull(last), 1.0))
        assertFailsWith<UnsupportedOperationException> { probe(hull(mirror(last)), 1.0) }
    }

    @Test
    fun aSiblingCannotHideInvalidOrUncertainTransformsOrMixedDimensions() {
        for (other in listOf(
            group("mirror", cube), mirror(cube, null), mirror(cube, listOf(0, false)),
            mirror(cube, listOf(0, RealInterval(-1.0, 1.0), 0)), mirror(cube, listOf(0, Double.MIN_VALUE, 0)),
            mirror(group("square")), mirror(group("union", cube, group("square"))),
        )) {
            val body = group("union", cube, other)
            assertFailsWith<UnsupportedOperationException> { volume(body) }
            assertFailsWith<UnsupportedOperationException> { probe(body, 1.0) }
        }
    }
}
