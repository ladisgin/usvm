package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Ac1015DxfTest {
    private fun entity(type: String, x: String, y: String, args: String): String {
        val cls = if (type == "LINE") "AcDbLine" else "AcDbCircle"
        return "0\n$type\n5\n1\n330\n1F\n100\nAcDbEntity\n8\n0\n6\nContinuous\n62\n7\n370\n15\n" +
            "100\n$cls\n10\n$x\n20\n$y\n30\n0.0\n$args"
    }

    private fun segment(x: Int, y: Int, u: Int, v: Int) =
        entity("LINE", x.toString(), y.toString(), "11\n$u\n21\n$v\n31\n0.0\n")

    private val frame = segment(4, 4, -4, 4) + segment(-4, -4, 4, -4) +
        segment(-4, 4, -4, -4) + segment(4, 4, 4, -4)
    private val hole = entity("CIRCLE", "0", "0", "40\n1.25\n")

    private fun drawing(entities: String): String = buildString {
        for (section in listOf("HEADER", "CLASSES", "TABLES", "BLOCKS", "ENTITIES", "OBJECTS")) {
            append("0\nSECTION\n2\n$section\n")
            if (section == "HEADER") append("9\n\$ACADVER\n1\nAC1015\n")
            if (section == "ENTITIES") append(entities)
            append("0\nENDSEC\n")
        }
        append("0\nEOF\n")
    }

    private fun reader(data: String) = LineDxf(mapOf("p" to data.toByteArray()))

    private fun probe(dxf: LineDxf, fn: Int, x: Double, fa: Int = 12) =
        dxf.classify(listOf("file", "\$fn", "\$fa", "\$fs"), listOf("p", fn, fa, 2),
            listOf(RealInterval(x - 0.01, x + 0.01), RealInterval(-0.01, 0.01)))

    @Test
    fun shuffledOuterRingAndCircularHoleRespectFragmentSettings() {
        val reader = reader(drawing(frame + hole))
        assertEquals(BoxRelation.OUTSIDE, probe(reader, 0, 0.0))
        assertEquals(BoxRelation.INSIDE, probe(reader, 0, -1.13))
        assertEquals(BoxRelation.OUTSIDE, probe(reader, 36, -1.13))
        assertEquals(BoxRelation.INSIDE, probe(reader, 36, 3.0))
        assertEquals(BoxRelation.INSIDE, probe(reader, 0, -1.13))
        assertNull(probe(reader, 0, -1.13, 8))
    }

    @Test
    fun arcCrossingZeroAndNonSimpleOrUnknownProfiles() {
        fun arc(a: Int, b: Int) = entity("ARC", "0", "0", "40\n1.25\n100\nAcDbArc\n50\n$a\n51\n$b\n")
        val arcs = arc(270, 90) + arc(90, 270)
        assertEquals(BoxRelation.OUTSIDE, probe(reader(drawing(frame + arcs)), 36, 0.0))
        for (content in listOf(frame + arc(270, 90), frame + hole + hole, frame + "0\nINSERT\n",
            frame + hole.replace("1.25", "1.25048828125"), frame + hole.replace("8\n0\n", "8\n1\n"),
            frame + hole.replace("1.25", "5.0"))) {
            assertNull(probe(reader(drawing(content)), 36, 0.0))
        }
    }
}
