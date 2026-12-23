package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IdealVolumeAffineTest {
    private val cube = BoundsNode("cube", listOf("size"), listOf(1), emptyList())
    private fun matrix(rows: List<*>) = BoundsNode("multmatrix", listOf("m"), listOf(rows), listOf(cube))
    private fun rotation(axis: List<*>, angle: Any = 90) =
        BoundsNode("rotate", listOf("v", "a"), listOf(axis, angle), listOf(cube))
    private fun point(x: Double, y: Double, z: Double) = listOf(x, y, z).map { RealInterval(it, it) }

    private fun roundTrip(node: BoundsNode, world: VolumeAxes) {
        val map = volumeMap(node, 3)
        val p = point(1.0, 2.0, 3.0)
        fun encloses(actual: VolumeAxes, expected: VolumeAxes) {
            assertEquals(3, actual.size)
            for ((axis, value) in actual.zip(expected)) {
                assertTrue(value.lower in axis.lower..axis.upper && axis.upper - axis.lower < 1e-10)
            }
        }
        encloses(map.forward(p), world)
        encloses(requireNotNull(map.inverse)(world), p)
    }

    @Test
    fun translatedReflectionAndLowerShear() {
        // Determinant -7, with an initial zero pivot.
        val rows = listOf(listOf(0, -2, 1, 7), listOf(3, 1, 0, -2), listOf(1, 0, -1, 5))
        roundTrip(matrix(rows + listOf(listOf(0, 0, 0, 1))), point(6.0, 3.0, 3.0))
        val lower = listOf(listOf(1, 0, 0, 0), listOf(0, 1, .5, 0), listOf(1, 0, 1, 0))
        roundTrip(matrix(lower), point(1.0, 3.5, 4.0))
        assertFailsWith<UnsupportedOperationException> { volumeMap(matrix(lower), 2) }
    }

    @Test
    fun changingDeterminantNeedsABoundAwayFromZero() {
        fun varying(t: Any) = matrix(listOf(listOf(t, 1, 0, 4), listOf(1, 1, 0, 0), listOf(0, 0, -1, 1)))
        val map = volumeMap(varying(RealInterval(0.0, .25)), 3)
        // x = 1/(1-t), y = 3-x, z = 3.
        val (x, y, z) = requireNotNull(map.inverse)(point(6.0, 3.0, -2.0))
        assertTrue(x.lower <= 1 && x.upper >= 4.0 / 3)
        assertTrue(y.lower <= 5.0 / 3 && y.upper >= 2)
        assertTrue(3.0 in z.lower..z.upper)
        for (bad in listOf(1, RealInterval(.9, 1.1), RealInterval(1.0, 2.0))) {
            assertFailsWith<UnsupportedOperationException> { volumeMap(varying(bad), 3) }
        }
    }

    @Test
    fun theInverseDistinguishesTwoProbesInsideTheEnvelope() {
        val body = matrix(listOf(listOf(1, 0, 0, 0), listOf(1, 1, 0, 0), listOf(0, 0, 1, 0)))
        fun check(y: Double, budget: Int = 100): Boolean? {
            val box = GeometryBox(listOf(.75, y, .5).map { RealInterval(it - .01, it + .01) })
            val probe = IntervalGeometryCheck.Probe(box, BoxRelation.INSIDE)
            return idealVolumeProbe(listOf(body), probe, budget, emptyMap(), false)
        }
        assertEquals(true, check(1.25))
        assertEquals(false, check(.25))
        assertFailsWith<DiagramBudgetExceeded> { check(1.25, 3) }
    }

    @Test
    fun axisMagnitudeIsRemovedAndItsSignIsPreserved() {
        roundTrip(rotation(listOf(2, -0.0, 0)), point(1.0, -3.0, 2.0))
        roundTrip(rotation(listOf(0, -3, 0)), point(-3.0, 2.0, 1.0))
        roundTrip(rotation(listOf(0, 0, 4)), point(-2.0, 1.0, 3.0))
        val turn = volumeMap(rotation(listOf(0, 0, -1), RealInterval(0.0, 90.0)), 3)
        val (x, y) = requireNotNull(turn.inverse)(point(1.0, 0.0, 0.0))
        assertTrue(x.lower <= 0 && x.upper >= 1 && y.lower <= 0 && y.upper >= 1)
        for (bad in listOf(listOf(0, 0, 0), listOf(1, 1, 0), listOf(0, 0, RealInterval(-1.0, 1.0)),
            listOf(0, 0, Double.MIN_VALUE))) {
            assertFailsWith<UnsupportedOperationException> { volumeMap(rotation(bad), 3) }
        }
        assertFailsWith<UnsupportedOperationException> { volumeMap(rotation(listOf(0, 0, 1)), 2) }
    }
}
