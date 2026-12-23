package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class IdealVolumeHullTest {
    private val base = listOf(listOf(-2, -2, -1), listOf(2, -2, -1), listOf(2, 2, -1), listOf(-2, 2, -1))
    private val top = listOf(listOf(-1, -1, 1), listOf(0, 1, 1), listOf(1, -1, 1))
    private val points = base + top
    private val bottom = listOf(0, 1, 2, 3)
    private val upper = listOf(4, 5, 6)
    private val outer = listOf(RealInterval(-2.0, 2.0), RealInterval(-2.0, 2.0), RealInterval(-1.0, 1.0))
    private val center = List(3) { RealInterval(-.1, .1) }

    private fun poly(vertices: List<*> = points, faces: List<*> = listOf(bottom, upper)) =
        BoundsNode("polyhedron", listOf("points", "faces", "convexity"), listOf(vertices, faces, null), emptyList())

    private fun group(op: String, vararg nodes: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), nodes.toList())

    private fun hull(body: BoundsNode = poly()) = group("hull", body)
    private fun compile(body: BoundsNode) = idealVolumeHull(hull(body), outer) {}

    @Test
    fun theOpenFacesNeedTheHullAndTheFinalDifferenceMustRetainMaterial() {
        fun inspect(body: BoundsNode) =
            idealSpatialObservation(listOf(body), IdealSpatialContract("nonempty", null), 10000)
        assertEquals("undetermined", inspect(poly())["relation"].asString)
        assertEquals("satisfied", inspect(hull())["relation"].asString)
        assertEquals("undetermined", inspect(group("difference", hull(), hull()))["relation"].asString)
    }

    @Test
    fun onlyStrictOverlapOfBothCapsAndHeightCertifiesAnInterior() {
        val primitive = requireNotNull(compile(poly()))
        assertEquals(outer, primitive.outer)
        assertEquals(BoxRelation.INSIDE, primitive.classify(center))
        val reversed = requireNotNull(compile(poly(faces = listOf(upper, bottom.reversed()))))
        assertEquals(BoxRelation.INSIDE, reversed.classify(center))
        fun box(x: RealInterval = center[0], z: RealInterval = center[2]) = listOf(x, center[1], z)
        assertEquals(BoxRelation.UNKNOWN, primitive.classify(box(z = RealInterval(-1.0, .5))))
        assertEquals(BoxRelation.UNKNOWN, primitive.classify(box(z = RealInterval(.5, 1.0))))
        assertEquals(BoxRelation.UNKNOWN, primitive.classify(box(RealInterval(.3, .6))))
        // Near the bottom the hull is wider than the triangle. Never use
        // a failed cap test to eliminate a cutter.
        assertEquals(BoxRelation.UNKNOWN, primitive.classify(box(RealInterval(1.1, 1.2), RealInterval(-.9, -.8))))
    }

    @Test
    fun requireTwoExplicitConvexHorizontalFaces() {
        assertNull(compile(poly(faces = listOf(bottom))))
        for (indices in listOf(listOf(4, 5, 5), listOf(4, 5, 7), listOf(4, 5, 6.5), listOf(4, 5, -1))) {
            assertNull(compile(poly(faces = listOf(bottom, indices))))
        }
        assertNull(compile(poly(faces = listOf(listOf(0, 2, 1, 3), upper))))
        assertNull(compile(poly(base + top.map { listOf(it[0], it[1], -1) })))
        assertNull(compile(poly(base + top.take(2) + listOf(listOf(1, -1, 0)))))
        assertNull(compile(poly(points + listOf(listOf(1, 1, 1)))))
        val concave = base.toMutableList().also { it[2] = listOf(-1, -1, -1) }
        assertNull(compile(poly(concave + top)))
        val varying = base + top.take(2) + listOf(listOf(RealInterval(.9, 1.1), -1, 1))
        assertEquals(BoxRelation.INSIDE, requireNotNull(compile(poly(varying))).classify(center))
        val collapsible = base + top.take(2) + listOf(listOf(RealInterval(-1.0, 1.1), -1, 1))
        assertNull(compile(poly(collapsible)))
    }

    @Test
    fun allowOnlyTransparentWrappersAndAnEnclosingOuterBox() {
        fun matrix(dx: Int): BoundsNode {
            val rows = listOf(listOf(1, 0, 0, dx), listOf(0, 1, 0, 0), listOf(0, 0, 1, 0), listOf(0, 0, 0, 1))
            return BoundsNode("multmatrix", listOf(null), listOf(rows), listOf(group("union", poly())))
        }
        assertEquals(BoxRelation.INSIDE, requireNotNull(compile(group("union", matrix(0)))).classify(center))
        assertNull(compile(matrix(1)))
        assertNull(compile(group("rotate", poly())))
        assertNull(compile(group("union", poly(), poly())))
        assertNull(idealVolumeHull(group("hull", poly(), poly()), outer) {})
        assertNull(idealVolumeHull(poly(), outer) {})
        assertNull(idealVolumeHull(hull(), null) {})
        assertNull(idealVolumeHull(hull(), center) {})
    }

    @Test
    fun constructionAndClassificationUseTheCallersBudget() {
        var left = 5
        fun charge() {
            if (--left < 0) throw DiagramBudgetExceeded("hull")
        }
        assertFailsWith<DiagramBudgetExceeded> { idealVolumeHull(hull(), outer, ::charge) }
        left = 1000
        val primitive = requireNotNull(idealVolumeHull(hull(), outer, ::charge))
        left = 2
        assertFailsWith<DiagramBudgetExceeded> { primitive.classify(center) }
    }
}
