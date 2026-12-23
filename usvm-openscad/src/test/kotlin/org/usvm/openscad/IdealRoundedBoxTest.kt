package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class IdealRoundedBoxTest {
    private fun primitive(op: String, vararg args: Pair<String, Any>) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, emptyList())
    private val cube = primitive("cube", "size" to 2)
    private fun sphere(n: Int) = primitive("sphere", "r" to 1, "\$fn" to n)
    private fun sum(a: BoundsNode, b: BoundsNode) =
        BoundsNode("minkowski", emptyList<String>(), emptyList<Any>(), listOf(a, b))
    private fun shift(v: List<*>, body: BoundsNode) =
        BoundsNode("translate", listOf("v"), listOf(v), listOf(body))
    private fun rotate(a: List<Int>, body: BoundsNode) =
        BoundsNode("rotate", listOf("a"), listOf(a), listOf(body))
    private fun near(x: Double, y: Double, z: Double) =
        GeometryBox(listOf(x, y, z).map { RealInterval(it - .0001, it + .0001) })

    private fun check(body: BoundsNode, box: GeometryBox, relation: BoxRelation, budget: Int = 50000): Boolean? {
        val probe = IntervalGeometryCheck.Probe(box, relation)
        return idealVolumeProbe(listOf(body), probe, budget, emptyMap(), false)
    }

    @Test
    fun bothSidesOfASphereFaceAtTheNegativeCorner() {
        for (n in 4..256 step 2) {
            val body = sum(cube, sphere(n))
            // Average four actual vertices on adjacent rings. Except for n=4
            // the face lies off the equator. Reflect into the negative octant,
            // where the origin is the closest stock point on all three axes.
            val ring = maxOf(1, n / 8)
            val side = n / 12
            val vertices = (ring - 1..ring).flatMap { i ->
                val polar = (2 * i + 1) * Math.PI / n
                (side..side + 1).map { j ->
                    val lon = 2 * Math.PI * j / n
                    listOf(StrictMath.sin(polar) * StrictMath.cos(lon),
                        StrictMath.sin(polar) * StrictMath.sin(lon), StrictMath.cos(polar))
                }
            }
            val face = List(3) { axis -> -vertices.sumOf { it[axis] } / 4 }
            fun box(scale: Double) = GeometryBox(face.map { RealInterval(it * scale - 1e-7, it * scale) })
            assertEquals(true, check(body, box(.99999), BoxRelation.INSIDE), "inside n=$n")
            assertEquals(true, check(body, box(1.00001), BoxRelation.OUTSIDE), "outside n=$n")
            // The closest corner touches the face. No positive overlap follows.
            assertNull(check(body, box(1.0), BoxRelation.OUTSIDE), "contact n=$n")
        }
    }

    @Test
    fun transformedCylinderAndStockRetainTheirLocalAxesInEitherOrder() {
        val stock = shift(listOf(-1, 2, 1), rotate(listOf(0, 0, 90), cube))
        val cylinder = primitive("cylinder", "h" to .5, "d" to 2, "\$fn" to 4)
        val kernel = shift(listOf(3, -4, -3), rotate(listOf(90, 0, 0), cylinder))
        // Y runs from -2.5 to 0. In XZ a unit diamond rounds [0,2] x [-2,0].
        for (body in listOf(sum(stock, kernel), sum(kernel, stock))) {
            assertEquals(true, check(body, near(-.2, -2.25, -2.7), BoxRelation.INSIDE))
            assertEquals(true, check(body, near(-.2, -2.25, -2.9), BoxRelation.OUTSIDE))
            assertEquals(true, check(body, near(-.2, -2.6, -2.7), BoxRelation.OUTSIDE))
        }
    }

    @Test
    fun movingFacesAndPolarCapsDoNotFillTheOuterEnvelope() {
        val body = sum(primitive("cube", "size" to listOf(RealInterval(2.0, 3.0), 2, 2)), sphere(8))
        // The equatorial and polar reach of this octagonal sphere is cos(pi/8).
        assertEquals(true, check(body, near(2.92, 1.0, 1.0), BoxRelation.INSIDE))
        assertNull(check(body, near(3.5, 1.0, 1.0), BoxRelation.INSIDE))
        assertNull(check(body, near(3.5, 1.0, 1.0), BoxRelation.OUTSIDE))
        assertEquals(true, check(body, near(1.0, 1.0, 2.925), BoxRelation.OUTSIDE))
        val middle = GeometryBox(List(3) { RealInterval(.5, 1.5) })
        assertEquals(true, check(sum(cube, sphere(256)), middle, BoxRelation.INSIDE, budget = 8))
        assertFailsWith<DiagramBudgetExceeded> {
            check(sum(cube, sphere(256)), near(-.5, -.5, -.5), BoxRelation.INSIDE, budget = 100)
        }
    }

    @Test
    fun asymmetricAndDegenerateOperandsCannotUseTheProjection() {
        val triangle = primitive("cylinder", "r" to 1, "\$fn" to 3)
        val cone = primitive("cylinder", "r1" to 1, "r2" to .5, "\$fn" to 8)
        val tiny = primitive("sphere", "r" to .0001, "\$fn" to 8)
        for (unsupported in listOf(triangle, sphere(5), cone, tiny)) {
            assertNull(requireNotNull(volumePrimitive(unsupported) {}).operand)
        }
        // The triangle reaches +1 but only -0.5 along X. Folding would invent material.
        assertNull(check(sum(cube, triangle), near(-.8, .5, .5), BoxRelation.INSIDE))
        val vanishing = primitive("sphere", "r" to RealInterval(0.0, 1.0), "\$fn" to 8)
        assertFailsWith<UnsupportedOperationException> {
            check(sum(cube, vanishing), near(-.5, -.5, -.5), BoxRelation.INSIDE)
        }
    }
}
