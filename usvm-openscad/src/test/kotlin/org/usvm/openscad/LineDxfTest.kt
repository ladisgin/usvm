package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LineDxfTest {
    private val square = listOf(0 to 0, 4 to 0, 4 to 4, 0 to 4)
    private fun drawing(points: List<Pair<Int, Int>> = square) = buildString {
        append("0\nSECTION\n2\nENTITIES\n")
        for ((a, b) in (points + points.first()).zipWithNext()) {
            append("0\nLINE\n8\n0\n10\n${a.first}\n11\n${b.first}\n20\n${a.second}\n21\n${b.second}\n")
        }
        append("0\nENDSEC\n0\nEOF\n")
    }
    private fun classify(text: String, x: Double = 1.0, y: Double = 1.0) =
        LineDxf(mapOf("p" to text.toByteArray())).classify(
            listOf("file"), listOf("p"), listOf(RealInterval(x, x + 0.5), RealInterval(y, y + 0.5))
        )

    @Test
    fun orientationDoesNotChangeParityAndBoundaryIsUnresolved() {
        for (points in listOf(square, square.reversed())) {
            assertEquals(BoxRelation.INSIDE, classify(drawing(points)))
            assertEquals(BoxRelation.OUTSIDE, classify(drawing(points), x = -2.0))
            assertNull(classify(drawing(points), x = 3.5))
        }
    }

    @Test
    fun rejectNonSimpleAndAmbiguousInput() {
        assertNull(classify(drawing(listOf(0 to 0, 4 to 4, 4 to 0, 0 to 4))))
        assertNull(classify(drawing(square + (0 to 2))))
        assertNull(classify(drawing().replaceFirst("11\n4", "11\n3")))
        assertNull(classify(drawing().replace("LINE", "ARC")))
        assertNull(classify(drawing().replace("4\n", "0.001\n")))
        assertNull(classify(drawing().replace("4\n", "4.0001\n")))
        assertNull(classify(drawing().removeSuffix("0\nEOF\n")))
    }
}
