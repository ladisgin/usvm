package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProbeSuggestionsTest {
    private fun node(name: String, vararg args: Pair<String?, Any?>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(name, args.map { it.first }, args.map { it.second }, children)

    private val cube = node("cube", null to listOf(64, 32, 40))
    private val cylinder = node("cylinder", "r" to 16, "h" to 40, "\$fn" to 0, "\$fs" to 2, "\$fa" to 12)

    private fun wrapper(name: String, arg: Any, child: BoundsNode) = node(name, null to arg, children = listOf(child))

    private fun cuts(vararg cutters: BoundsNode) =
        probeSuggestions(listOf(node("difference", children = listOf(cube) + cutters)), maxNodes = 100)

    private fun JsonObject.pair(index: Int) = getAsJsonArray("pairs")[index].asJsonObject

    private fun checkBox(pair: JsonObject, kind: String, low: String, high: String) {
        assertEquals(JsonParser.parseString("""{"min":$low,"max":$high}"""), pair[kind])
    }

    @Test
    fun offsetsUseHalfWidthAndLocalHeight() {
        val report = cuts(cube, node("cube", null to 32, "center" to true),
            node("cube", "size" to listOf(96, 64, 16)))
        assertEquals(6, report.getAsJsonArray("pairs").size())
        assertEquals("lower", report.pair(0)["cap"].asString)
        assertEquals("upper", report.pair(1)["cap"].asString)
        checkBox(report.pair(0), "inner", "[31,15,1]", "[33,17,3]")
        checkBox(report.pair(0), "outer", "[31,15,-3]", "[33,17,-1]")
        checkBox(report.pair(1), "inner", "[31,15,37]", "[33,17,39]")
        checkBox(report.pair(1), "outer", "[31,15,41]", "[33,17,43]")
        checkBox(report.pair(2), "inner", "[-1,-1,-15]", "[1,1,-13]")
        checkBox(report.pair(5), "outer", "[47,31,17]", "[49,33,19]")
    }

    @Test
    fun unsetExperimentalFragmentErrorUsesTheDefault() {
        val tool = node("cylinder", "r" to 16, "h" to 40, "\$fe" to null)
        assertEquals(cuts(cylinder), cuts(tool))
        assertEquals(1, cuts(node("cylinder", "\$fe" to -1))["skipped"].asInt)
    }

    @Test
    fun cylinderRadiiAndDiametersUseTheNarrowerEnd() {
        val report = cuts(node("cylinder", null to 40, null to 32, null to 16, null to true),
            node("cylinder", "h" to 40, "d1" to 32, "d2" to 64, "center" to true),
            node("cylinder", "h" to 40, "d" to 32, "center" to true))
        for (i in listOf(0, 2, 4)) {
            checkBox(report.pair(i), "inner", "[-1,-1,-19]", "[1,1,-17]")
            checkBox(report.pair(i + 1), "outer", "[-1,-1,21]", "[1,1,23]")
        }
    }

    @Test
    fun localCapsSurviveReflectionsPermutationsAndScaling() {
        val scale = wrapper("scale", listOf(-2, 3, 4), cylinder)
        val turn = wrapper("rotate", listOf(90, 0, 90), scale)
        val place = wrapper("translate", listOf(30, 10), wrapper("mirror", listOf(1, 0), turn))
        val axis = node("rotate", "a" to 90, "v" to listOf(0, -2, 0), children = listOf(cylinder))
        val report = cuts(wrapper("color", "red", place), axis, wrapper("rotate", -90, cube))
        checkBox(report.pair(0), "inner", "[18,8,-3]", "[26,12,3]")
        checkBox(report.pair(0), "outer", "[34,8,-3]", "[42,12,3]")
        checkBox(report.pair(2), "inner", "[-3,-1,-1]", "[-1,1,1]")
        checkBox(report.pair(4), "inner", "[15,-33,1]", "[17,-31,3]")
    }

    @Test
    fun boxPreservingMatricesCanExchangeAndReflectAxes() {
        val rows = listOf(listOf(0, 0, -2, 10), listOf(0, 3, 0, 1), listOf(1, 0, 0, 5))
        val affine = rows + listOf(listOf(0, 0, 0, 1))
        val report = cuts(wrapper("multmatrix", rows, cylinder))
        assertEquals(report, cuts(node("multmatrix", "m" to affine, children = listOf(cylinder))))
        checkBox(report.pair(0), "inner", "[4,-2,4]", "[8,4,6]")
        checkBox(report.pair(1), "outer", "[-76,-2,4]", "[-72,4,6]")
        assertTrue(report.getAsJsonObject("skippedByOperator").entrySet().isEmpty())
    }

    @Test
    fun unsupportedMatricesSkipEachBranchOnce() {
        val unit = listOf(listOf(1, 0, 0, 0), listOf(0, 1, 0, 0), listOf(0, 0, 1, 0))
        val invalid = listOf(
            unit.take(2), unit.map { it.take(3) }, unit + listOf(listOf(0, 0, 0, 2)),
            unit + listOf(listOf(1, 0, 0, 1)), unit.take(2) + listOf(unit[1]),
            unit.take(2) + listOf(listOf(0, 0, 0, 1)), unit.take(2) + listOf(listOf(0, 1e-16, 1, 0)),
            unit.take(2) + listOf(listOf(0, 0, 1, Double.NaN)),
        )
        val branches = invalid.map { wrapper("multmatrix", it, wrapper("rotate", 37, cylinder)) }
        val report = cuts(*branches.toTypedArray(), wrapper("rotate", 47, cube), cylinder)
        assertEquals(invalid.size + 1, report["skipped"].asInt)
        assertEquals(JsonParser.parseString("""{"multmatrix":8,"rotate":1}"""), report["skippedByOperator"])
        assertEquals(2, report.getAsJsonArray("pairs").size())
    }

    @Test
    fun pathIndicesIncludeBackgroundButPolarityIgnoresIt() {
        val background = node("background", children = listOf(cylinder))
        val nested = node("difference", children = listOf(cylinder, cube))
        val both = node("intersection", children = listOf(cube, cylinder))
        val root = node("difference", children = listOf(background, cube, nested, both))
        val report = probeSuggestions(listOf(cube, node("union", children = listOf(root))), maxNodes = 100)
        assertEquals(0, report["skipped"].asInt)
        assertEquals(6, report.getAsJsonArray("pairs").size())
        assertEquals("cylinder", report.pair(0)["operator"].asString)
        assertEquals("cube", report.pair(2)["operator"].asString)
        assertEquals("[1,0,2,0]", report.pair(0)["path"].toString())
        assertEquals("[1,0,3,0]", report.pair(2)["path"].toString())
        assertEquals("[1,0,3,1]", report.pair(4)["path"].toString())
    }

    @Test
    fun unsupportedSubtreesAndCollapsedBoxesAreSkippedIndividually() {
        val invalid = listOf(
            node("hull", children = listOf(cylinder, cube)), node("cube", "size" to -1),
            node("cube", "size" to listOf(2, 3)), node("cube", "center" to 1),
            node("cube", "size" to Double.MIN_VALUE), node("cylinder", "r" to 0),
            node("cylinder", "r1" to 1), node("cylinder", "d" to 1, "r" to 1),
            node("cylinder", "h" to Double.NaN), node("cylinder", "r" to 1, "r" to 2),
            wrapper("translate", listOf(1e30, 0, 0), cube), wrapper("rotate", 45, cube),
            wrapper("mirror", listOf(1, 1, 0), cylinder), wrapper("scale", listOf(0, 1, 1), cylinder),
            wrapper("scale", Double.MAX_VALUE, cube), wrapper("color", listOf(0, 2, 0), cylinder),
        )
        val report = cuts(*invalid.toTypedArray(), cylinder)
        assertEquals(invalid.size, report["skipped"].asInt)
        assertEquals(2, report.getAsJsonArray("pairs").size())
        assertEquals("cylinder", report.pair(0)["operator"].asString)
    }

    @Test
    fun truncationRequiresAnActualOmittedPair() {
        assertFalse(cuts(*Array(8) { cube })["truncated"].asBoolean)
        val report = cuts(*Array(9) { cube })
        assertTrue(report["truncated"].asBoolean)
        assertEquals(16, report.getAsJsonArray("pairs").size())
        assertEquals("[0,8]", report.pair(15)["path"].toString())
    }

    private fun GeometryExecution.shape(name: String, children: List<Any> = emptyList(), vararg values: Any) =
        node(listOf(name, values.map { null }, values.toList(), children, listOf(name)))

    @Test
    fun deepTransformChainAtExactBudgetKeepsPathAndLocalOrder() {
        val depth = 4096
        val geometry = GeometryExecution(depth + 4, 1)
        val base = geometry.shape("cube")
        var tool = geometry.shape("cylinder", emptyList(), 40, 16, 16)
        repeat(depth) { tool = geometry.shape("translate", tool, listOf(1, 0, 0)) }
        tool = geometry.shape("scale", tool, listOf(2, 1, 1))
        val tree = geometry.shape("difference", base + tool)
        for (report in listOf(geometry.suggestProbes(tree), geometry.trackingFrame(tree, mutableMapOf()))) {
            val lower = report.pair(0)
            assertEquals(depth + 3, report["maxDepth"].asInt)
            assertEquals(depth + 4, report["visited"].asInt)
            assertEquals(listOf(0, 1) + List(depth + 1) { 0 }, lower.getAsJsonArray("path").map { it.asInt })
            checkBox(lower, "inner", "[8190,-1,1]", "[8194,1,3]")
            checkBox(report.pair(1), "outer", "[8190,-1,41]", "[8194,1,43]")
        }
    }

    @Test
    fun hiddenAndTruncatedDuplicatesAreCountedEvenForSharedHandles() {
        val geometry = GeometryExecution(15, 1)
        val tool = geometry.shape("cylinder")
        val background = geometry.shape("background", tool)
        val hidden = geometry.shape("hull", tool)
        val children = background + geometry.shape("cube") + List(9) { tool.single() } + hidden
        val tree = geometry.shape("difference", children)
        val report = geometry.trackingFrame(tree, mutableMapOf())
        assertTrue(report["truncated"].asBoolean)
        assertEquals(1, report["skipped"].asInt)
        assertEquals(11, report.pair(0)["occurrences"].asInt)
        assertEquals("[0,9]", report.pair(15)["path"].toString())
        for (overflow in listOf(tree + tool, geometry.shape("difference", children + background))) {
            for (track in listOf(false, true)) {
                val failure = assertFailsWith<DiagramBudgetExceeded> {
                    if (track) geometry.trackingFrame(overflow, mutableMapOf()) else geometry.suggestProbes(overflow)
                }
                assertEquals("Probe traversal exceeds 15 CSG occurrences", failure.message)
            }
        }
    }

    @Test
    fun reportSizeBudgetCoversRepeatedPathsAcrossFrames() {
        val geometry = GeometryExecution(5000, 1)
        var tree = geometry.shape("difference", geometry.shape("cube") + geometry.shape("cylinder"))
        repeat(4094) { tree = geometry.shape("union", tree) }
        val budget = ProbePathBudget()
        repeat(4) { geometry.trackingFrame(tree, mutableMapOf(), budget) }
        val failure = assertFailsWith<DiagramBudgetExceeded> {
            geometry.trackingFrame(tree, mutableMapOf(), budget)
        }
        assertEquals("Probe report exceeds 32768 path indices", failure.message)
    }

    @Test
    fun checkOccurrenceLimitBeforeReportingMissingKeys() {
        val roots = listOf(node("union", children = listOf(cube, cube)), cube)
        assertFailsWith<DiagramBudgetExceeded> { probeSuggestions(roots, 3, mutableMapOf()) }
        assertFailsWith<UnsupportedOperationException> { probeSuggestions(roots, 4, mutableMapOf()) }
    }

    @Test
    fun deepTransformsOverManyCuttersHaveASeparateWorkLimit() {
        val geometry = GeometryExecution(522, 1)
        val tool = geometry.shape("cylinder").single()
        var tree = geometry.shape("difference", geometry.shape("cube") + List(260) { tool })
        repeat(260) { tree = geometry.shape("translate", tree, listOf(1, 0, 0)) }
        val failure = assertFailsWith<DiagramBudgetExceeded> { geometry.suggestProbes(tree) }
        assertEquals("Probe transformation work exceeds 66816 steps", failure.message)
    }
}
