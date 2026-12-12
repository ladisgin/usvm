package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AggregateProbeTest {
    private val x = RealInterval(1.0, 2.0)
    private val far = GeometryBox(List(3) { RealInterval(20.0, 21.0) })
    private fun probe(lo: Double, hi: Double) =
        GeometryBox(listOf(RealInterval(lo, hi), RealInterval(0.1, 0.2), RealInterval(0.1, 0.2)))

    private fun node(op: String, vararg children: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), children.toList())

    private fun cube(size: Any = 1, center: Boolean = false) =
        BoundsNode("cube", listOf(null, "center"), listOf(size, center), emptyList())

    private fun translated(offset: Number) =
        BoundsNode("translate", listOf(null), listOf(listOf(offset, 0, 0)), listOf(cube()))

    private fun resize(size: Any, child: BoundsNode = cube()) =
        BoundsNode("resize", listOf(null), listOf(size), listOf(child))

    private val faces = listOf(listOf(0, 1, 2), listOf(0, 3, 1), listOf(1, 3, 2), listOf(2, 3, 0))
    private fun tetrahedron(width: Any = x, triangles: Any = faces): BoundsNode {
        val points = listOf(listOf(0, 0, 0), listOf(width, 0, 0), listOf(0, 1, 0), listOf(0, 0, 1))
        return BoundsNode("polyhedron", listOf("points", "faces"), listOf(points, triangles), emptyList())
    }

    @Test
    fun remoteProbeIsSeparatedFromEveryAdmittedAggregate() {
        for (shape in listOf(
            node("render", cube(x)), node("hull", cube(x), translated(1)),
            node("minkowski", cube(x), cube()), resize(listOf(x, x, x)), tetrahedron(),
        )) {
            assertTrue(outsideAggregate(shape, far), shape.toString())
            assertTrue(outsideAggregate(shape, probe(-3.0, -2.0)))
            assertFalse(outsideAggregate(shape, probe(0.1, 0.2)))
            assertFalse(outsideAggregate(shape, probe(2.0, 2.1)))
            assertFalse(outsideAggregate(shape, far.copy(distortion = 2.0)))
            assertFalse(outsideAggregate(shape, far.copy(translationMagnitude = 63.0)))
        }
    }

    @Test
    fun hullBridgesTheGapAndSumExtendsPastEitherOperand() {
        val hull = node("hull", cube(), translated(4))
        assertFalse(outsideAggregate(hull, probe(2.0, 3.0)))
        assertFalse(outsideAggregate(hull, probe(5.001, 6.0)))
        assertTrue(outsideAggregate(hull, probe(5.1, 6.0)))
        val sum = node("minkowski", cube(x), translated(4))
        assertFalse(outsideAggregate(sum, probe(6.5, 7.0)))
        assertTrue(outsideAggregate(sum, probe(7.1, 8.0)))
        val negative = node("minkowski", translated(-4), translated(-3))
        assertFalse(outsideAggregate(negative, probe(-6.0, -5.0)))
    }

    @Test
    fun resizeUsesTheMeasuredSpanAndRejectsAutoOrTranslatedShapes() {
        val resized = resize(listOf(6, 1, 1), cube(2, center = true))
        assertFalse(outsideAggregate(resized, probe(-3.0, -2.8)))
        assertTrue(outsideAggregate(resized, probe(3.1, 4.0)))
        assertFalse(outsideAggregate(resize(listOf(0, 1, 1)), far))
        assertFalse(outsideAggregate(resize(listOf(1, 1, 1), translated(30)), far))
        val auto = resized.copy(labels = listOf(null, "auto"), values = listOf(listOf(1, 1, 1), true))
        assertFalse(outsideAggregate(auto, far))
    }

    @Test
    fun malformedOrPotentiallyDegenerateOperandsNeverProveSeparation() {
        val invalidFaces = listOf(faces.drop(1), faces + faces[0], faces.dropLast(1) + listOf(faces[0]),
            faces.dropLast(1) + listOf(faces.last().reversed()), faces.drop(1) + listOf(listOf(1, 2, 4)))
        for (triangles in invalidFaces) assertFalse(outsideAggregate(tetrahedron(triangles = triangles), far))
        for (width in listOf(RealInterval(-1.0, 1.0), 0.001, Double.NaN, 1000))
            assertFalse(outsideAggregate(tetrahedron(width), far))
        assertFalse(outsideAggregate(node("render", cube(RealInterval(-1.0, 2.0))), far))
        assertFalse(outsideAggregate(node("hull", cube(), node("unknown")), far))
        assertFalse(outsideAggregate(node("hull", cube(), cube()).copy(labels = listOf("bogus")), far))
        assertFalse(outsideAggregate(node("minkowski", cube(), cube(100)), far))
    }
}
