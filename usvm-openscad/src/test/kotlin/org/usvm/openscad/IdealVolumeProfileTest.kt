package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdealVolumeProfileTest {
    private val rect = listOf(RealInterval(2.0, 4.0), RealInterval(-1.0, 0.0))

    private fun shape(op: String, vararg args: Pair<String?, Any?>) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, emptyList())

    private fun bounds(node: BoundsNode, child: List<RealInterval>? = null) =
        requireNotNull(idealProfileEnvelope(node, child) {})

    @Test
    fun primitivesCoverIntervalsAndUndefinedDiameterOrRadius() {
        val width = AffineValue.input("w", RealInterval(1.0, 5.0))
        val square = bounds(shape("square", null to listOf(width, 2), "center" to true))
        assertTrue(square[0].lower <= -2.5 && square[0].upper >= 2.5)
        assertTrue(square[1].lower <= -1.0 && square[1].upper >= 1.0)
        val circle = bounds(shape("circle", "r" to null, "d" to width, "\$fn" to 8))
        assertTrue(circle.all { it.lower <= -2.5 && it.upper >= 2.5 })
        val round = bounds(shape("circle", "r" to 3, "d" to null))
        assertEquals(List(2) { RealInterval(-3.0, 3.0) }, round)
        assertNull(idealProfileEnvelope(shape("circle", "d" to 1, "r" to 1), null) {})
    }

    @Test
    fun positionalFlagsDoNotOverrideANumericCircleDiameter() {
        val expected = bounds(shape("circle", "d" to 5.25, "\$fn" to 36))
        for (flag in listOf(false, true, null)) {
            val circle = shape("circle", "d" to 5.25, "\$fn" to 36, null to flag)
            assertEquals(expected, bounds(circle))
            val solid = requireNotNull(idealAreaPrimitive(circle, expected) {})
            assertEquals(BoxRelation.INSIDE, solid.classify(listOf(RealInterval(2.0, 2.1), RealInterval(-.1, .1))))
        }
        for (circle in listOf(
            shape("circle", "d" to 4, null to false, null to false),
            shape("circle", "d" to 4, "r" to 1, null to false),
            shape("circle", "d" to 4, null to 1),
            shape("circle", "d" to null, null to false),
        )) assertFailsWith<UnsupportedOperationException> { bounds(circle) }
    }

    @Test
    fun verticesAreChargedAndOuterBoundsDoNotAssumeConvexity() {
        val points = listOf(listOf(2, 0), listOf(4, -1), listOf(3, 0), listOf(4, 0))
        assertEquals(rect, bounds(shape("polygon", "points" to points, "paths" to null)))
        val mesh = shape("polyhedron", "points" to points.map { it + RealInterval(0.0, 2.0) },
            "faces" to listOf(listOf(0, 1, 2)))
        var cost = 0
        assertEquals(rect + RealInterval(0.0, 2.0), idealProfileEnvelope(mesh, null) { cost++ })
        assertEquals(points.size, cost)
        assertFailsWith<DiagramBudgetExceeded> {
            idealProfileEnvelope(mesh, null) { throw DiagramBudgetExceeded("vertices") }
        }
        assertNull(idealProfileEnvelope(shape("polyhedron", "points" to points), null) {})
    }

    @Test
    fun roundOffsetAndProjectionUseOnlySafeDirectionsOfInclusion() {
        assertEquals(rect, bounds(shape("offset", null to -3), rect))
        val expanded = bounds(shape("offset", "r" to RealInterval(-1.0, 3.0)), rect)
        assertTrue(expanded[0].lower <= -1.0 && expanded[0].upper >= 7.0)
        assertTrue(expanded[1].lower <= -4.0 && expanded[1].upper >= 3.0)
        assertEquals(rect, bounds(shape("projection", "cut" to true), rect + RealInterval(1.0, 3.0)))
        assertNull(idealProfileEnvelope(shape("projection"), rect) {})
    }

    @Test
    fun onlyAnInwardMiterHasAKnownPlanarEnvelope() {
        assertEquals(rect, bounds(shape("offset", "delta" to RealInterval(-3.0, 0.0)), rect))
        assertEquals(rect, bounds(shape("offset", "delta" to -1, "chamfer" to true), rect))
        for (node in listOf(
            shape("offset", "delta" to 4),
            shape("offset", "delta" to RealInterval(-3.0, .01)),
            shape("offset", "delta" to null),
            shape("offset", "delta" to -1, "r" to 2),
            shape("offset", "delta" to -1, "chamfer" to 1),
        )) assertNull(idealProfileEnvelope(node, rect) {})
    }

    @Test
    fun extrusionIncludesBothCapsAndIntermediateRotations() {
        val cone = bounds(shape("linear_extrude", "height" to 3, "center" to null, "scale" to 0,
            "twist" to null, "slices" to null, "convexity" to null), rect)
        assertTrue(cone[0].lower <= 0.0 && cone[0].upper >= 4.0)
        assertEquals(RealInterval(0.0, 3.0), cone[2])
        val twist = bounds(shape("linear_extrude", "height" to RealInterval(2.0, 6.0), "center" to true,
            "scale" to listOf(2, 1), "twist" to 360), rect)
        assertTrue(twist.take(2).all { it.lower <= -8.0 && it.upper >= 8.0 })
        assertTrue(twist[2].lower <= -3.0 && twist[2].upper >= 3.0)
        assertNull(idealProfileEnvelope(shape("linear_extrude", "height" to 2), null) {})
        assertNull(idealProfileEnvelope(shape("linear_extrude", "height" to 1, "scale" to -2), rect) {})
    }

    @Test
    fun partialRevolutionAlsoEnclosesProfilesAtNegativeX() {
        val profile = listOf(-rect[0], rect[1])
        val box = bounds(shape("rotate_extrude", "angle" to -60), profile)
        assertEquals(List(2) { RealInterval(-4.0, 4.0) } + rect[1], box)
        assertEquals(box, bounds(shape("rotate_extrude", "angle" to null, "convexity" to null), profile))
        assertNull(idealProfileEnvelope(shape("rotate_extrude", null to "file.dxf"), rect) {})
    }
}
