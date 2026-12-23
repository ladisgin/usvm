package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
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
