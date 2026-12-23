package org.usvm.openscad

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdealSvgPathTest {
    private val triangle = "M0 0L8 0 0 6Z"
    private fun svg(path: String = triangle, options: String = "") =
        """<svg xmlns="http://www.w3.org/2000/svg" width="10mm" height="6.1mm"><path d="$path" $options/></svg>"""
    private fun parse(source: String) = readIdealSvg(source.toByteArray()) {}

    @Test
    fun repeatedLinesAndCubicsUseThePreviousEndpoint() {
        val source = svg("m 1,1 2,0 c 1,1 2,1 2,2 0,1 -5e-1,1 -2,2 L1 5z",
            """fill="none" stroke="#000000" stroke-width="0.1" style="fill:none;fill-opacity:1" """)
        val path = assertNotNull(parse(source))
        assertTrue(BigDecimal(path.height.lower) <= BigDecimal("6.1") && BigDecimal("6.1") <= BigDecimal(path.height.upper))
        assertEquals(listOf(2, 4, 4, 2, 2), path.segments.map { it.size })
        val controls = path.segments[2]
        for ((point, expected) in controls.zip(listOf(5.0 to 3.0, 5.0 to 4.0, 4.5 to 4.0, 3.0 to 5.0))) {
            assertTrue(expected.first in point[0].lower..point[0].upper)
            assertTrue(expected.second in point[1].lower..point[1].upper)
        }
        assertEquals(path.segments.first().first(), path.segments.last().last())
    }

    @Test
    fun supportsInertEditorMetadataAndOutwardRounding() {
        val gradient = """<linearGradient id="x"><stop offset="0.5" style="stop-opacity:0.3; stop-color:#abc;"/></linearGradient>"""
        val doc = svg("M .1 1 l.2 0 C 4 1 4 2 3 3 z", """style="stroke: black; fill: #ABC;" """)
            .replace("<svg ", """<svg xmlns:inkscape="http://www.inkscape.org/namespaces/inkscape" inkscape:version="1" """)
            .replace("<path ", "<defs>$gradient</defs><path ")
        val x = assertNotNull(parse("""<?xml version="1.0" encoding="UTF-8"?>""" + doc)).segments.first().last()[0]
        assertTrue(BigDecimal(x.lower) < BigDecimal("0.3") && BigDecimal("0.3") < BigDecimal(x.upper))
    }

    @Test
    fun rejectsIncompleteOrAmbiguousContours() {
        for (path in listOf("", "M0 0", "M0 0L1 1Z", "L0 0 1 0 1 1Z", triangle.dropLast(1),
                triangle + triangle, "M0 0L1 1M2 2L3 4Z", "M0 0H4 V4Z", "M0 0L1 1 2,3,Z",
                "M0 0L1,,1 2 3Z", "M,0 0L1 1 2 3Z", "M0 0L1 1 C2 3 4 5 6Z", "M0 0L1e300 1 2 3Z",
                "M4090 0 l10 0 0 2z", "M0 0L" + "1 1 ".repeat(512) + "Z")) {
            assertNull(parse(svg(path)), path)
        }
    }

    @Test
    fun rejectsOtherScalesAndPossibleGeometryChanges() {
        val doc = svg()
        for (invalid in listOf(doc.replace("10mm", "10px"), doc.replace("6.1mm", "0mm"),
                doc.replace("<svg ", """<svg viewBox="0 0 5 5" """),
                doc.replace("</svg>", """<path d="$triangle"/></svg>"""),
                doc.replace("<path", "<circle"), doc.replace("<path", "<g><path").replace("</svg>", "</g></svg>"),
                svg(options = """style="display:none" """), svg(options = """transform="scale(2)" """),
                svg(options = """style="stroke:none;fill:#abc;transform:scale(2)" """),
                svg(options = """style="fill:none;fill:#abc" """), svg(options = """opacity="0" """),
                doc.replace("<path ", """<defs><path d="$triangle"/></defs><path """),
                doc.replace("<path ", """<defs><linearGradient href="#x"/></defs><path """),
                svg(options = """fill="url(#x)" """), svg(options = """clip-path="url(#x)" """))) {
            assertNull(parse(invalid), invalid)
        }
    }

    @Test
    fun rejectsDeclarationsEntitiesAndMalformedDocumentsAndPropagatesBudget() {
        val doc = svg()
        for (bad in listOf("<!DOCTYPE svg SYSTEM \"file:///missing\">", "<?xml-stylesheet href=\"file:///missing\"?>",
                "<?xml version=\"1.0\" encoding=\"UTF-16\"?>", "<!-- ignored -->", " ".repeat(65536))) {
            assertNull(parse(bad + doc))
        }
        assertNull(parse(doc.replace("M0", "M&#48;")))
        assertNull(parse(doc + doc))
        assertNull(parse(doc.dropLast(1)))
        assertFailsWith<DiagramBudgetExceeded> {
            var remaining = 4
            readIdealSvg(doc.toByteArray()) { if (--remaining < 0) throw DiagramBudgetExceeded("path budget") }
        }
    }
}
