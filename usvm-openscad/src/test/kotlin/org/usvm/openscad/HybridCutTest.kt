package org.usvm.openscad

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HybridCutTest {
    private val engine = GeometryExecution(4096, 20, hybrid = true) { _, _ -> false }
    private val through = """{"kind":"disjoint_box","min":[-0.15,-0.15,-0.1],"max":[0.15,0.15,1.01]}"""
    private val span = """{"kind":"bounds","min":[0,0,0],"max":[8,4,2],"tolerance":0.01}"""

    private fun shape(name: String, vararg args: Pair<String?, Any?>, children: List<Any> = emptyList()) =
        engine.node(listOf(name, args.map { it.first }, args.map { it.second }, children))

    private fun move(x: Number, y: Number, z: Number, children: List<Any>) =
        shape("translate", "v" to listOf(x, y, z), children = children)

    private fun cube(x: Number, y: Number, z: Number) = shape("cube", "size" to listOf(x, y, z))

    private fun drill(radius: Double, n: Int) =
        shape("cylinder", "r" to radius, "h" to 2, "center" to true, "\$fn" to n)

    @Test
    fun compactHolesRetainTheUsualContactGuard() {
        val plate = shape("color", null to "Blue", "a" to 1, children = move(-2, -2, -0.5, cube(4, 4, 1)))
        fun drillAt(x: Double, n: Int) = move(0, 0, 0.5, shape("difference", children = plate +
            shape("rotate", null to listOf(0, 0, 180), children = move(x, 0, 0, drill(0.3, n)))))
        for (n in listOf(20, 32)) assertTrue(engine.check(listOf(through, drillAt(0.0, n))))
        // The shifted bore is tangent to the probe's -X support plane.
        assertFalse(engine.check(listOf(through, drillAt(0.15, 32))))
        assertEquals(2, engine.analyticalDecisions)
        assertEquals(1, engine.geometryFallbacks)
    }

    @Test
    fun hullCanOnlyBeIgnoredAfterValidatingAllItsChildren() {
        fun corner(x: Int, radius: Double) =
            shape("translate", null to listOf(x, 0), children = drill(radius, 128))
        fun plate(radius: Double) = shape("hull", children = corner(-5, radius) + corner(5, 1.0))
        fun drilled(radius: Double) =
            move(0, 0, 0.5, shape("difference", children = plate(radius) + drill(0.75, 128)))
        assertTrue(engine.check(listOf(through, drilled(1.0))))
        assertFalse(engine.check(listOf(through, drilled(0.001))))
        // The hull itself spans the gap even when both operands miss it.
        assertFalse(engine.check(listOf(through, plate(1.0))))
        assertEquals(1, engine.analyticalDecisions)
        assertEquals(2, engine.geometryFallbacks)
    }

    @Test
    fun compactGuardIsNotAvailableAfterLargeTranslationsOrContractions() {
        val bore = drill(0.3, 32)
        val translated = move(-300, 0, 0.5, move(300, 0, 0, bore))
        val scaled = shape("scale", null to 0.5, children = bore)
        for (hole in listOf(translated, scaled)) {
            assertFalse(engine.check(listOf(through, hole)))
        }
        assertEquals(2, engine.geometryFallbacks)
    }

    @Test
    fun ambiguousContactsAndInvalidSubtreesDeferToTheKernel() {
        val body = shape("union", children = cube(4, 2, 2) + move(4, 2, 0, cube(4, 2, 2)))
        val far = move(10, 0, 0, cube(1, 1, 1))
        fun cut(first: List<Any>, second: List<Any>) = shape("difference", children = first + second)
        assertFalse(engine.check(listOf(span, cut(body, far))))
        val box = cube(8, 4, 2)
        assertFalse(engine.check(listOf(span, cut(box, far + move(0, 0, 0, emptyList())))))
        assertFalse(engine.check(listOf(span, cut(box, cut(far, shape("sphere"))))))
        var nested = box
        repeat(40) { nested = shape("union", children = nested) }
        assertFalse(engine.check(listOf(span, cut(nested, far))))
        assertEquals(4, engine.geometryFallbacks)
    }

    @Test
    fun contactingCutsAndTangentBoresDeferToTheKernel() {
        val body = cube(8, 4, 2)
        fun cut(tools: List<Any>) = shape("difference", children = body + tools)
        val first = move(2, 1, -1, cube(1, 1, 4))
        val second = move(3, 2, -1, cube(1, 1, 4))
        val diagonal = move(-1, -1, -1, cube(5, 3, 4)) + move(4, 2, -1, cube(5, 3, 4))
        val nested = shape("difference", children = cube(6, 3, 2) + first + second)
        for (tools in listOf(first + second, diagonal, nested)) {
            assertFalse(engine.check(listOf(span, cut(tools))))
        }
        val throughHole = shape("cylinder", "r" to 0.3, "h" to 4, "\$fn" to 32)
        val tangent = cut(move(0.3, 2, -1, throughHole))
        val inside = """{"kind":"contains_box","min":[6,1,0.5],"max":[7,1.5,1]}"""
        assertFalse(engine.check(listOf(inside, tangent)))
        assertFalse(engine.check(listOf(span, tangent)))
        val free = """{"kind":"disjoint_box","min":[0.2,1.9,0.5],"max":[0.4,2.1,1]}"""
        assertFalse(engine.check(listOf(free, tangent)))
        assertEquals(6, engine.geometryFallbacks)
    }

    @Test
    fun ordinaryCylindersDoNotRequireTheAdditionalCompactGuard() {
        val outside = """{"kind":"disjoint_box","min":[10,10,10],"max":[11,11,11]}"""
        for (radius in listOf(1.0, 1.5)) {
            val tool = move(80, 2, -1, shape("cylinder", "r" to radius, "h" to 4, "\$fn" to 16))
            val model = shape("difference", children = cube(8, 4, 2) + tool)
            assertTrue(engine.check(listOf(outside, model)))
        }
        assertEquals(2, engine.analyticalDecisions)
        assertEquals(0, engine.geometryFallbacks)
    }

    @Test
    fun severalClausesCanExhaustTheOptionalTraversalAndStillRender() {
        val bounded = GeometryExecution(40, 1, hybrid = true) { _, _ -> true }
        fun part(op: String, v: List<Int>, children: List<Any> = emptyList()) =
            bounded.node(listOf(op, listOf(null), listOf(v), children))
        val hole = part("translate", listOf(2, 1, -1), part("cube", listOf(3, 2, 4)))
        val model = bounded.node(listOf("difference", emptyList<Any>(), emptyList<Any>(),
            part("cube", listOf(8, 4, 2)) + hole))
        val probe = """{"kind":"disjoint_box","min":[10,10,10],"max":[11,11,11]}"""
        val checks = (listOf(span) + List(10) { probe }).joinToString(",")
        assertTrue(bounded.check(listOf("""{"kind":"all","checks":[$checks]}""", model)))
        assertEquals(1, bounded.geometryFallbacks)
        assertEquals(1, bounded.evaluations)
    }

    @Test
    fun survivingFacesBoundTheResultButAnOuterBoxAloneDoesNot() {
        val block = shape("hull", children = cube(2, 4, 2) + move(6, 0, 0, cube(2, 4, 2)))
        fun cut(mask: List<Any>) = shape("difference", children = block + mask)
        val hole = move(1, 2, 1, drill(0.5, 16))
        assertTrue(engine.check(listOf(span, cut(hole))))
        // The cutter removes the entire upper X face.
        assertFalse(engine.check(listOf(span, cut(move(7, -1, -1, cube(2, 6, 4))))))
        // No witness survives removal of the whole block.
        assertFalse(engine.check(listOf(span, cut(block))))
        // Invalid or unsupported masks must not disappear in the proof.
        assertFalse(engine.check(listOf(span, cut(shape("sphere")))))
        assertFalse(engine.check(listOf(span, cut(shape("cube", "size" to -1)))))
        assertEquals(1, engine.analyticalDecisions)
        assertEquals(4, engine.geometryFallbacks)
    }
}
