package org.usvm.openscad

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TriangleIntersectionsTest {
    private fun p(x: Number, y: Number, z: Number = 0) = listOf(x, y, z)
    private val base = listOf(p(0, 0), p(4, 0), p(0, 4))
    private val faces = listOf(listOf(0, 1, 2), listOf(3, 4, 5))

    private fun expect(simple: Boolean, vararg other: List<Number>) {
        for (order in listOf(other.toList(), other.reversed())) {
            for (pair in listOf(base + order, order + base)) {
                assertEquals(simple, simpleTriangles(pair, faces, 100), "$pair")
            }
        }
    }

    @Test
    fun coplanarInteriorsAndBoundaryContacts() {
        expect(true, p(3, 3), p(4, 4), p(5, 3))
        expect(false, p(1, 1), p(2, 1), p(1, 2))
        expect(false, p(1, -1), p(1, 5), p(5, 1))
        expect(false, p(1, 0), p(2, -1), p(2, -2))
        expect(false, p(1, 0), p(2, 0), p(2, -2))
    }

    @Test
    fun vertexAndEdgeAdjacencyUsesCoordinates() {
        expect(true, p(0, 0), p(-1, 0), p(0, -1))
        expect(true, p(0, 0), p(4, 0), p(1, -1))
        expect(true, p(0, 0), p(4, 0), p(1, 1, 1e-120))
        expect(false, p(0, 0), p(4, 0), p(1, 1))
        expect(false, p(0, 0), p(2, 1, -1), p(2, 1, 1))
        expect(false, p(0, 0), p(2, 0), p(1, -1))
        expect(false, p(4, 0), p(0, 0), p(0, 4))
    }

    @Test
    fun properPiercingAndNearMiss() {
        expect(false, p(1, 1, 1), p(1, 1, -1), p(2, 2, 1))
        expect(true, p(3, 3, 1), p(3, 3, -1), p(4, 3, 1))
        expect(false, p(1, 1, 0), p(1, 1, 1), p(2, 2, 1))
        expect(true, p(0, 0), p(-1, 1, 1), p(-1, 1, -1))
    }

    @Test
    fun roundingDegeneracyAndUnsupportedMeshes() {
        val single = faces.take(1)
        assertTrue(simpleTriangles(base, single, 10))
        assertFalse(simpleTriangles(listOf(p(1, 0), p(1.000001, 0), p(1, 1)), single, 10))
        assertFalse(simpleTriangles(listOf(p(1, 0), p(2, 0), p(3, 0)), single, 10))
        assertFailsWith<UnsupportedOperationException> { simpleTriangles(base, emptyList(), 10) }
        assertFailsWith<UnsupportedOperationException> { simpleTriangles(base, listOf(listOf(0, 1)), 10) }
        assertFailsWith<DiagramBudgetExceeded> { simpleTriangles(base, single, 2) }
    }
}
