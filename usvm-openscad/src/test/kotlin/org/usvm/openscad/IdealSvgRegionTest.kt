package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class IdealSvgRegionTest {
    private fun asset(d: String) =
        """<svg xmlns="http://www.w3.org/2000/svg" width="20mm" height="10mm"><path d="$d"/></svg>""".toByteArray()
    private fun region(d: String) = IdealSvgRegion(requireNotNull(readIdealSvg(asset(d)) {}), true) {}
    private fun probe(x: Double, y: Double) = listOf(RealInterval(x - .01, x + .01), RealInterval(y - .01, y + .01))

    @Test
    fun diagonalEdgesInEitherDirectionAndMultipleWindings() {
        for (path in listOf("M0 0 L4 0 0 4z", "M0 0 L0 4 4 0z")) {
            val triangle = region(path)
            assertEquals(BoxRelation.INSIDE, triangle.classify(probe(-1.0, 1.0)))
            assertEquals(BoxRelation.OUTSIDE, triangle.classify(probe(1.0, -1.0)))
            assertEquals(BoxRelation.UNKNOWN, triangle.classify(probe(.1, .1)))
        }
        val twice = region("M0 0 L4 0 4 4 0 4 0 0 4 0 4 4 0 4Z")
        assertEquals(BoxRelation.UNKNOWN, twice.classify(probe(0.0, 0.0)))
    }

    @Test
    fun nestedSubpathsLeaveAHoleInEitherDirection() {
        for (inner in listOf("m2 2l4 0 0 4-4 0z", "m2 2l0 4 4 0 0-4z")) {
            val shape = region("M2 1L10 1 10 9 2 9Z" + inner)
            assertEquals(BoxRelation.OUTSIDE, shape.classify(probe(0.0, 0.0)))
            assertEquals(BoxRelation.INSIDE, shape.classify(probe(3.0, 0.0)))
            assertEquals(BoxRelation.UNKNOWN, shape.classify(probe(-2.0, 0.0)))
        }
    }

    @Test
    fun aCubicMayBeReplacedByItsChordOnlyAwayFromTheControlHull() {
        for (inner in listOf("m1 1c0 6 2 8 8 8L9 1Z", "M1 1L9 1 9 9C3 9 1 7 1 1Z")) {
            val shape = region("M0 0L10 0 10 10 0 10Z" + inner)
            // Both probes overlap the cubic's bounding box, on opposite sides of its control hull.
            assertEquals(BoxRelation.OUTSIDE, shape.classify(probe(2.0, 2.0)))
            assertEquals(BoxRelation.INSIDE, shape.classify(probe(-3.5, -3.5)))
            // At (-1,-1) the curve encloses the probe in the hole, but the chord would miss it.
            assertEquals(BoxRelation.UNKNOWN, shape.classify(probe(-1.0, -1.0)))
            assertEquals(BoxRelation.UNKNOWN, shape.classify(probe(.005, .005)))
        }
    }

    @Test
    fun groupedPolygonUsesTheViewportUnitsAndReflectsYAboutTheScaledHeight() {
        for ((unit, mm, divisor) in listOf(Triple("mm", "1", 1), Triple("", "25.4", 72), Triple("px", "25.4", 96))) {
            val source = """
                <svg xmlns="http://www.w3.org/2000/svg" width="20$unit" height="12$unit" viewBox="0 0 10 6">
                  <g id="layer" data-name="Layer 2">
                    <polygon points="1 1 3 1 3 3 1 3" fill="#fff200"/>
                  </g>
                </svg>
            """.trimIndent()
            val shape = IdealSvgRegion(assertNotNull(readIdealSvg(source.toByteArray()) {}), false) {}
            val k = mm.toDouble() / divisor
            assertEquals(BoxRelation.INSIDE, shape.classify(probe(4 * k, 8 * k)), unit)
            assertEquals(BoxRelation.OUTSIDE, shape.classify(probe(4 * k, 4 * k)), unit)
            val (x, y) = shape.bounds
            // Cross-multiply to check enclosure of the exact rational extrema, including non-binary scales.
            for ((axis, low, high) in listOf(Triple(x, 2, 6), Triple(y, 6, 10))) {
                assertTrue(BigDecimal(axis.lower) * divisor.toBigDecimal() <= BigDecimal(mm) * low.toBigDecimal())
                assertTrue(BigDecimal(axis.upper) * divisor.toBigDecimal() >= BigDecimal(mm) * high.toBigDecimal())
                assertEquals(low * k, axis.lower, 1e-10)
                assertEquals(high * k, axis.upper, 1e-10)
            }
        }
    }

    @Test
    fun curvedExtentMakesTheCenterUncertainEvenNearTheOppositeStraightEdge() {
        val loop = region("M0 0 L6 0 C10 1 10 5 6 6 L0 6Z")
        // The center along X can lie anywhere between 3 and 5.
        assertEquals(BoxRelation.UNKNOWN, loop.classify(probe(-4.0, 0.0)))
        assertEquals(BoxRelation.INSIDE, loop.classify(probe(-2.0, 0.0)))
        assertEquals(BoxRelation.OUTSIDE, loop.classify(probe(-6.0, 0.0)))
        assertEquals(BoxRelation.UNKNOWN, loop.classify(probe(3.0, 0.0)))
    }

    @Test
    fun theCacheSeparatesCentersAndDoesNotHideTraversalCosts() {
        val data = mapOf("a.svg" to asset("M1 1L3 1 3 3 1 3z"))
        var count = 0
        val cache = IdealSvgImports(data) { count++ }
        val node = BoundsNode("import", listOf("file"), listOf("a.svg"), emptyList())
        val original = assertNotNull(cache.read(node))
        val cost = count
        assertSame(original, cache.read(node))
        assertEquals(cost, count)
        val centered = assertNotNull(cache.read(node.copy(labels = listOf("file", "center"), values = listOf("a.svg", true))))
        val before = count
        assertEquals(BoxRelation.OUTSIDE, original.classify(probe(0.0, 0.0)))
        assertEquals(BoxRelation.INSIDE, centered.classify(probe(0.0, 0.0)))
        assertTrue(count > before)
        assertFailsWith<UnsupportedOperationException> { cache.read(node.copy(values = listOf("missing.svg"))) }
    }

    @Test
    fun unsupportedContourIsCachedWithoutHidingArgumentsOrExhaustion() {
        val data = mapOf("a.svg" to asset("M1 1L3 1 3 3 1 3"))
        var count = 0
        val cache = IdealSvgImports(data) { count++ }
        val node = BoundsNode("import", listOf("file"), listOf("a.svg"), emptyList())
        assertNull(cache.read(node))
        val cost = count
        assertTrue(cost > 0)
        assertNull(cache.read(node.copy(labels = listOf("file", "center"), values = listOf("a.svg", true))))
        assertEquals(cost, count)
        for (label in listOf("dpi", "center")) {
            assertFailsWith<UnsupportedOperationException> {
                cache.read(node.copy(labels = listOf("file", label), values = listOf("a.svg", 1)))
            }
        }
        val limited = IdealSvgImports(data) { throw DiagramBudgetExceeded("limit") }
        repeat(2) { assertFailsWith<DiagramBudgetExceeded> { limited.read(node) } }
    }

    @Test
    fun defaultReflectionRequiresTheProfileAndAnIdealContract() {
        val ir = JsonParser.parseString("""{"inputs":{},"goal":["lit",[]],"idealDefaultMirror":true}""").asJsonObject
        assertFailsWith<IllegalArgumentException> { validateMachineIr(ir) }
        ir.add("idealCsgContract", JsonParser.parseString("""{"kind":"nonempty","dimension":3}"""))
        assertFailsWith<IllegalArgumentException> { validateMachineIr(ir) }
        ir.addProperty("idealDefaultMirror", "true")
        assertFailsWith<IllegalArgumentException> { validateMachineIr(ir) }
    }
}
