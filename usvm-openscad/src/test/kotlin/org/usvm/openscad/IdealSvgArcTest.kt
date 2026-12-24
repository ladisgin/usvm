package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdealSvgArcTest {
    private fun svg(d: String, title: String = "") =
        """<svg xmlns="http://www.w3.org/2000/svg" width="20mm" height="20mm">$title<path d="$d"/></svg>"""

    private fun parse(source: String) = readIdealSvg(source.toByteArray()) {}

    private fun checkPoint(p: VolumeAxes, x: Double, y: Double) {
        assertTrue(x in p[0].lower..p[0].upper && y in p[1].lower..p[1].upper, "$p misses ($x, $y)")
    }

    @Test
    fun smoothCubicsReflectOnlyThePreviousCubicsSecondControl() {
        val d = "M1 2c1 0 2 1 3 1s1 2 3 1 2 1 3 2S13 8 14 9L15 7s2 1 3 1Z"
        val edges = assertNotNull(parse(svg(d))).segments
        checkPoint(edges[1][1], 5.0, 3.0)
        checkPoint(edges[2][1], 9.0, 3.0)
        checkPoint(edges[3][1], 11.0, 7.0)
        checkPoint(edges[3][2], 13.0, 8.0)
        assertEquals(edges[5].first(), edges[5][1])
    }

    @Test
    fun relativeArcsAndCompactNumbersUseTheUnitlessViewportScale() {
        val source = """
            <svg xmlns="http://www.w3.org/2000/svg" width="20" height="20" viewBox="0 0 20 20">
              <title>Slot</title>
              <g id="layer" data-name="Layer 2">
                <path d="M2 2A100,100,0,0,0,6,2a2,2,0,0,1,.5,1 2 2 0 0 1-1 2s-.5.5-2 1Z" fill="#231f20"/>
              </g>
            </svg>
        """.trimIndent()
        val edges = assertNotNull(parse(source)).segments
        val k = 25.4 / 72
        checkPoint(edges[0].last(), 6 * k, 2 * k)
        checkPoint(edges[1].last(), 6.5 * k, 3 * k)
        checkPoint(edges[2].last(), 5.5 * k, 5 * k)
        assertEquals(edges[3].first(), edges[3][1])
        checkPoint(edges[3].last(), 3.5 * k, 6 * k)
    }

    @Test
    fun arcBulgesRemainUnknownWhileDistantProbesUseTheWinding() {
        fun region(arc: String) =
            IdealSvgRegion(assertNotNull(parse(svg("M2 5A$arc 6 5L6 15 2 15Z"))), false) {}
        fun probe(x: Double, y: Double) = listOf(RealInterval(x - .01, x + .01), RealInterval(y - .01, y + .01))
        for (sweep in 0..1) {
            val small = region("2 2 0 0 $sweep")
            assertEquals(BoxRelation.INSIDE, small.classify(probe(4.0, 10.0)))
            assertEquals(BoxRelation.OUTSIDE, small.classify(probe(8.0, 10.0)))
            assertEquals(BoxRelation.UNKNOWN, small.classify(probe(4.0, 16.0)))
            assertEquals(BoxRelation.UNKNOWN, small.classify(probe(4.0, 14.0)))
        }
        // SVG increases both radii by two to reach the second endpoint.
        assertEquals(BoxRelation.UNKNOWN, region("1 2 0 0 1").classify(probe(4.0, 18.0)))
        assertEquals(BoxRelation.UNKNOWN, region("2 1 90 0 1").classify(probe(4.0, 18.0)))
        assertEquals(BoxRelation.UNKNOWN, region("5 5 0 1 0").classify(probe(4.0, 6.0)))
        assertEquals(BoxRelation.INSIDE, region("100 100 0 0 0").classify(probe(4.0, 10.0)))
    }

    @Test
    fun rejectsAmbiguousOrDegenerateArcsAndNonPlainTitles() {
        for (edge in listOf("A0 2 0 0 1 6 5", "A2 -2 0 0 1 6 5", "A2 2 0 0 1 2 5", "a2 2 0 1 0 0 0",
                "A2 2 0 01 6 5", "A2 2 0 2 0 6 5", "A2 2 0 0 1.0 6 5", "A2 2 0 0 1 6", "S1 2 3")) {
            assertNull(parse(svg("M2 5${edge}L6 15 2 15Z")), edge)
        }
        for (title in listOf("Slot", "<g><title>Slot</title></g>", "<title><g/></title>",
                "<title>Slot &amp; pin</title>", """<title id="name">Slot</title>""")) {
            assertNull(parse(svg("M2 5L6 5 6 15Z", title)), title)
        }
    }

    @Test
    fun rejectNearCoincidentArcEndpointsThatCanBecomeAFullTurn() {
        // With sweep=0, OpenSCAD 2021.01 can round both directions to
        // 90 degrees and draw a complete circle including (0,14).
        assertNull(parse(svg("M0 10 A4 4 0 0 0 1e-16 10 L2 14 -2 14 Z")))
    }

    @Test
    fun newCommandsChargeForExtraParametersAndReflectedControls() {
        var budget = 0
        assertNotNull(readIdealSvg(svg("M1 1L3 3 4 6Z").toByteArray()) { budget++ })
        for (edge in listOf("a2 2 0 0 0 2 2", "S2 1 3 3")) {
            var left = budget
            assertFailsWith<DiagramBudgetExceeded> {
                readIdealSvg(svg("M1 1${edge}L4 6Z").toByteArray()) {
                    if (--left < 0) throw DiagramBudgetExceeded("SVG budget")
                }
            }
        }
    }
}
