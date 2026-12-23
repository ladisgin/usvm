package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IdealCylinderTest {
    private fun cylinder(n: Int) =
        BoundsNode("cylinder", listOf("r", "\$fn"), listOf(.03, n), emptyList())

    @Test
    fun checkBothSidesOfAnEdgeForEveryFragmentCount() {
        for (n in 3..256) {
            val body = cylinder(n)
            assertTrue(needsIdealFacets(body))
            var work = 0
            val solid = requireNotNull(volumePrimitive(body) { work++ })
            // Compute a midpoint from actual vertices, independently of the
            // half-plane normals. Even at n=256 both boxes lie in the disk.
            val i = (n * 7 / 11)
            val a = 2 * Math.PI * i / n
            val b = 2 * Math.PI * (i + 1) / n
            fun probe(scale: Double): VolumeAxes {
                fun span(pair: Double): RealInterval {
                    val v = scale * .015 * pair
                    return RealInterval(v - 1e-9, v + 1e-9)
                }
                return listOf(span(StrictMath.cos(a) + StrictMath.cos(b)),
                    span(StrictMath.sin(a) + StrictMath.sin(b)), RealInterval(.25, .75))
            }
            assertEquals(BoxRelation.INSIDE, solid.classify(probe(.99999)), "n=$n")
            assertEquals(BoxRelation.UNKNOWN, solid.classify(probe(1.0)), "n=$n")
            assertEquals(BoxRelation.OUTSIDE, solid.classify(probe(1.00001)), "n=$n")
            // The triangle's inner test can already succeed on the disk r/2.
            assertTrue(work in (n + 1)..(3 * n), "n=$n work=$work")
        }
    }

    @Test
    fun theLastCornerRemainsReachableWithTheOriginalTraversalBudget() {
        val cube = BoundsNode("cube", listOf("size"), listOf(.1), emptyList())
        val scaled = BoundsNode("scale", listOf("v"), listOf(listOf(1, 1, 1)), listOf(cube))
        val corner = BoundsNode("translate", listOf("v"), listOf(listOf(.99, .99, .99)), listOf(scaled))
        val box = GeometryBox(List(3) { RealInterval(0.0, 1.0) })
        val probe = IntervalGeometryCheck.Probe(box, BoxRelation.INSIDE, partialOverlap = true)
        val contract = IdealSpatialContract("intersects_box", probe)
        val result = idealSpatialObservation(listOf(corner), contract, 30)
        assertEquals("satisfied", result["relation"].asString)
    }

    @Test
    fun theNativeGuardAndTheIdealTraversalBudgetAreIndependent() {
        val body = cylinder(256)
        val box = GeometryBox(listOf(RealInterval(.028, .029), RealInterval(0.0, .0001), RealInterval(.25, .75)))
        val failure = assertFailsWith<UnsupportedOperationException> {
            classifyGeometry(body.operator, body.labels, body.values, 0, box) { _, _ -> error("primitive") }
        }
        assertTrue("native facet and vertex guard" in failure.message.orEmpty())
        val contract = IdealSpatialContract("contains_box", IntervalGeometryCheck.Probe(box, BoxRelation.INSIDE))
        assertFailsWith<DiagramBudgetExceeded> { idealSpatialObservation(listOf(body), contract, 100) }
        val result = idealSpatialObservation(listOf(body), contract, 1000)
        assertEquals("satisfied", result["relation"].asString)
    }
}
