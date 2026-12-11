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
    fun onlyTerminalPointsCanUseAnOppositeSubvolume() {
        val geometry = GeometryExecution(100, 2, continuousSearch = true) { _, _ -> false }
        val cube = geometry.make("cube", listOf("size"), listOf(5))
        val crossing = """{"kind":"contains_box","min":[4,1,1],"max":[6,2,2]}"""
        val args = listOf(crossing, cube)
        assertEquals(false, geometry.check(args, proposeCandidate = true))
        assertEquals(false, geometry.check(args, proposeCandidate = true))
        assertEquals(false, geometry.check(listOf(crossing.replace("contains", "disjoint"), cube), true))
        assertEquals(2, geometry.pointDecisions)
        assertEquals(1, geometry.cacheHits)
        assertEquals(0, geometry.evaluations)
        assertFalse(geometry.check(args))
        assertEquals(1, geometry.evaluations)
    }

    @Test
    fun contactOrInsufficientStripBudgetFallsBackOnce() {
        for ((limit, high) in listOf(100 to 5, 1 to 6)) {
            val geometry = GeometryExecution(limit, 1, continuousSearch = true) { _, _ -> true }
            val cube = geometry.make("cube", listOf("size"), listOf(5))
            val query = """{"kind":"contains_box","min":[4,1,1],"max":[$high,2,2]}"""
            assertEquals(true, geometry.check(listOf(query, cube), true))
            assertEquals(1, geometry.evaluations)
            assertEquals(0, geometry.pointDecisions)
        }
    }

    @Test
    fun hybridResolvesBothProbePolaritiesAndCachesFallback() {
        val geometry = GeometryExecution(100, 1, hybrid = true) { _, _ -> false }
        val cube = geometry.make("cube", listOf("size"), listOf(10))
        val inside = """{"kind":"contains_box","min":[1,1,1],"max":[2,2,2]}"""
        val outside = inside.replace("contains_box", "disjoint_box")
        assertTrue(geometry.check(listOf(inside, cube)))
        assertFalse(geometry.check(listOf(outside, cube)))
        assertEquals(2, geometry.analyticalDecisions)
        assertEquals(0, geometry.evaluations)
        val sphere = geometry.make("sphere")
        repeat(2) { assertFalse(geometry.check(listOf(inside, sphere))) }
        assertEquals(1, geometry.geometryFallbacks)
        assertEquals(1, geometry.evaluations)
        assertEquals(1, geometry.cacheHits)
        assertFailsWith<DiagramBudgetExceeded> { geometry.check(listOf(outside, sphere)) }
    }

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
