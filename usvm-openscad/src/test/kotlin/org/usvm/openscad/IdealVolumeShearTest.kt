package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdealVolumeShearTest {
    private val cube = BoundsNode("cube", listOf("size"), listOf(1), emptyList())
    private fun matrix(rows: List<*>) = BoundsNode("multmatrix", listOf("m"), listOf(rows), listOf(cube))
    private fun shear(yz: Any, dy: Any = 0, dz: Any = 0, zz: Any = 1) =
        listOf(listOf(1, 0, 0, 0), listOf(0, 1, yz, dy), listOf(0, 0, zz, dz))

    private fun contains(body: BoundsNode, y: Double, z: Double): Boolean? {
        val p = GeometryBox(listOf(.5, y, z).map { RealInterval(it - .02, it + .02) })
        val query = IntervalGeometryCheck.Probe(p, BoxRelation.INSIDE)
        return idealVolumeProbe(listOf(body), query, 4096, emptyMap(), false)
    }

    @Test
    fun aTranslatedShearDoesNotFillItsEnvelope() {
        // y' = y - (z + 5)/2, z' = z + 5. Both probes are in the
        // outer envelope. Only the first pulls back into the unit cube.
        val body = matrix(shear(-.5, -2.5, 5))
        assertEquals(true, contains(body, -2.6, 5.85))
        assertEquals(false, contains(body, -1.7, 5.85))
    }

    @Test
    fun varyingShearNeedsOneProofForEverySlope() {
        val moving = matrix(shear(RealInterval(-.5, 0.0)))
        assertEquals(true, contains(moving, .3, .85))
        assertEquals(true, contains(matrix(shear(-.5)), -.2, .85))
        assertEquals(false, contains(matrix(shear(0)), -.2, .85))
        assertNull(contains(moving, -.2, .85))
    }

    @Test
    fun backSubstitutionIncludesBothShearsAndNegativePivots() {
        val rows = listOf(listOf(-2, 3, 4, 5), listOf(0, 2, -2, 3), listOf(0, 0, -4, 8), listOf(0, 0, 0, 1))
        val map = volumeMap(matrix(rows), 3)
        val local = listOf(RealInterval(.5, 1.5), RealInterval(1.0, 3.0), RealInterval(2.0, 4.0))
        val bounds = map.forward(local)
        val expected = listOf(RealInterval(13.0, 29.0), RealInterval(-3.0, 5.0), RealInterval(-8.0, 0.0))
        for ((out, exact) in bounds.zip(expected)) {
            assertTrue(out.lower <= exact.lower && exact.upper <= out.upper)
        }
        val world = listOf(21.0, 1.0, -4.0).map { RealInterval(it, it) }
        val source = requireNotNull(map.inverse)(world)
        for ((axis, value) in source.zip(listOf(1.0, 2.0, 3.0))) {
            assertTrue(axis.lower <= value && value <= axis.upper && axis.upper - axis.lower < 1e-10)
        }
    }

    @Test
    fun rejectSingularOrNonAffineMatricesAndKeepPlanarRestrictions() {
        val rows = shear(.5)
        val lower = rows.take(2) + listOf(listOf(1, 0, 1, 0))
        val projective = rows + listOf(listOf(0, 0, 1, 1))
        for (bad in listOf(shear(.5, zz = 0), shear(.5, zz = RealInterval(-.1, .1)), projective)) {
            assertFailsWith<UnsupportedOperationException> { volumeMap(matrix(bad), 3) }
        }
        assertFailsWith<UnsupportedOperationException> { volumeMap(matrix(rows), 2) }
        assertFailsWith<UnsupportedOperationException> { volumeMap(matrix(lower), 2) }
    }
}
