package org.usvm.openscad

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdealStlTopologyTest {
    private fun valid(faces: List<List<StlPoint>>) = validStlShell(faces) {}

    private fun tetra(x: Double = 0.0, right: Double = x + 1.0) = buildList {
        val a = StlPoint(x, 0.0, 0.0)
        val b = StlPoint(right, 0.0, 0.0)
        val c = StlPoint(x, 1.0, 0.0)
        val d = StlPoint(x, 0.0, 1.0)
        add(listOf(a, c, b))
        add(listOf(a, b, d))
        add(listOf(a, d, c))
        add(listOf(b, c, d))
    }

    private fun square(r: Double, z: Double) = listOf(
        StlPoint(-r, -r, z), StlPoint(r, -r, z), StlPoint(r, r, z), StlPoint(-r, r, z),
    )

    private fun bipyramid(top: StlPoint) = buildList {
        val base = square(1.0, 0.0)
        val bottom = StlPoint(0.0, 0.0, -2.0)
        for (i in base.indices) {
            val j = (i + 1) % 4
            add(listOf(top, base[i], base[j]))
            add(listOf(bottom, base[j], base[i]))
        }
    }

    @Test
    fun onlyClosedOutwardShells() {
        val t = tetra()
        assertTrue(valid(t))
        assertTrue(valid(tetra(1.0, Math.nextUp(1f).toDouble())))
        assertFalse(valid(t.drop(1)))
        assertFalse(valid(t.drop(1) + listOf(t.first().reversed())))
        assertFalse(valid(t.map { it.reversed() }))
        assertFalse(valid(t + t))
        assertFalse(valid(tetra(1.0, 1.0)))
    }

    @Test
    fun orientationAndSeparationHoldComponentByComponent() {
        val far = tetra(3.0)
        assertTrue(valid(tetra() + far))
        assertFalse(valid(tetra() + far.map { it.reversed() }))
        // Two independent cycles in the link of a single pinched vertex.
        assertFalse(valid(tetra() + tetra(1.0)))
        val nested = tetra().map { face ->
            face.map { p -> StlPoint(.125 + .125 * p.x, .125 + .125 * p.y, .125 + .125 * p.z) }
        }
        assertFalse(valid(tetra() + nested))
    }

    @Test
    fun positiveVolumeAndPairedEdgesDoNotExcludeSelfIntersections() {
        assertTrue(valid(bipyramid(StlPoint(0.0, 0.0, 0.0))))
        // A flat cap folded across a shared edge, then a degenerate triangle.
        assertFalse(valid(bipyramid(StlPoint(2.0, 0.0, 0.0))))
        assertFalse(valid(bipyramid(StlPoint(1.0, 0.0, 0.0))))
        // At z=-0.5 the two square sections cross. The corresponding
        // triangular faces also share a vertex on the equator.
        assertFalse(valid(bipyramid(StlPoint(2.0, 0.0, -1.0))))
    }

    @Test
    fun deferredSelfIntersectionCannotSupplyMaterial() {
        val crossed = bipyramid(StlPoint(2.0, 0.0, -1.0))
        val mesh = IdealStl(crossed, {}, deferSweep = true)
        assertFalse(mesh.shellVerified)
        assertFailsWith<UnsupportedOperationException> { mesh.seeds().firstOrNull() }
        assertFailsWith<UnsupportedOperationException> { mesh.classify(mesh.bounds) }
        assertFalse(mesh.shellVerified)
        assertTrue(mesh.columns == 0)
    }

    @Test
    fun throughHoleIsAConnectedOrientedShell() {
        val rings = listOf(square(2.0, 0.0), square(2.0, 1.0), square(1.0, 1.0), square(1.0, 0.0))
        val shell = buildList {
            for (k in rings.indices) {
                val a = rings[k]
                val b = rings[(k + 1) % 4]
                for (i in a.indices) {
                    val j = (i + 1) % 4
                    add(listOf(a[i], a[j], b[j]))
                    add(listOf(a[i], b[j], b[i]))
                }
            }
        }
        assertTrue(valid(shell))
        assertFalse(valid(shell.dropLast(1)))
    }

    @Test
    fun budgetIncludesPairwiseIntersectionChecks() {
        var left = 9 // four faces, four vertices and one broad-phase batch
        assertFailsWith<DiagramBudgetExceeded> {
            validStlShell(tetra()) { if (--left < 0) throw DiagramBudgetExceeded("pair budget") }
        }
    }
}
