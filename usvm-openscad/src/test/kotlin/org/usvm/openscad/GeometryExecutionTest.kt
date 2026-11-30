package org.usvm.openscad

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GeometryExecutionTest {
    private fun GeometryExecution.make(
        name: String, labels: List<String?> = emptyList(), args: List<Any?> = emptyList(), children: List<Any> = emptyList(),
    ) = node(listOf(name, labels, args, children))

    @Test
    fun orderedChildrenAndPreciseArgumentsSurviveInterning() {
        val rendered = mutableListOf<String>()
        val geometry = GeometryExecution(16, 2) { source, _ -> rendered.add(source); false }
        val cube = geometry.make("cube", listOf(null), listOf(listOf(1.0000000000000002, 2, 3)))
        val label = geometry.make("text", listOf("text", "size"), listOf("a\"b\\c\n", 3))
        val first = geometry.make("difference", children = cube + label)
        val second = geometry.make("difference", children = label + cube)
        assertFalse(geometry.check(listOf("{}", first)))
        assertFalse(geometry.check(listOf("{}", geometry.make("difference", children = cube + label))))
        assertFalse(geometry.check(listOf("{}", second)))
        assertEquals(4, geometry.nodeCount)
        assertEquals(2, geometry.evaluations)
        assertEquals(1, geometry.cacheHits)
        assertEquals("difference(){\ncube([1.0000000000000002,2.0,3.0]);\ntext(text=\"a\\\"b\\\\c\\n\",size=3.0);\n}\n", rendered.first())
        assertTrue(rendered.last().indexOf("text") < rendered.last().indexOf("cube"))
        assertFailsWith<DiagramBudgetExceeded> { geometry.check(listOf("other contract", first)) }
    }

    @Test
    fun rejectsExternalModulesInvalidLabelsAndFakeChildren() {
        val geometry = GeometryExecution(8, 3) { _, _ -> error("kernel should never be called") }
        assertFailsWith<UnsupportedOperationException> { geometry.make("import", listOf(null), listOf("model.stl")) }
        assertFailsWith<UnsupportedOperationException> { geometry.make("sphere", listOf("bad-name"), listOf(1)) }
        assertFailsWith<UnsupportedOperationException> { geometry.make("sphere", listOf(null), listOf(Double.NaN)) }
        assertFailsWith<UnsupportedOperationException> { geometry.make("translate", children = listOf("cube();")) }
        assertFailsWith<UnsupportedOperationException> { geometry.check(listOf("{}", listOf("cube();"))) }
    }

    @Test
    fun dxfAssetsRejectArbitraryFilenamesAndContentSubstitution() {
        for (name in listOf("../escape.dxf", "0".repeat(64) + ".dxf")) {
            val program = JsonParser.parseString("""{"dxfAssets":{"$name":"ZHg="}}""").asJsonObject
            assertFailsWith<IllegalArgumentException> { readDxfAssets(program) }
        }
        val name = "0".repeat(64) + ".dxf"
        val geometry = GeometryExecution(8, 3, mapOf(name to byteArrayOf(0)))
        assertFailsWith<UnsupportedOperationException> { geometry.make("import", listOf("file"), listOf("../$name")) }
        assertFailsWith<UnsupportedOperationException> {
            geometry.make("import", listOf("file", "file"), listOf(name, "/tmp/outside.dxf"))
        }
    }

    @Test
    fun boundsExpansionOfSharedSubtreesBeforeKernelInvocation() {
        val geometry = GeometryExecution(6, 1) { _, _ -> error("kernel should never be called") }
        var shape = geometry.make("cube")
        repeat(3) { shape = geometry.make("union", children = shape + shape) }
        assertFailsWith<DiagramBudgetExceeded> { geometry.check(listOf("{}", shape)) }
        assertEquals(0, geometry.evaluations)
    }
}
