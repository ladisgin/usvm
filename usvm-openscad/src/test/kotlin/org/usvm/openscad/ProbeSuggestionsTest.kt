package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProbeSuggestionsTest {
    private fun node(name: String, vararg args: Pair<String?, Any?>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(name, args.map { it.first }, args.map { it.second }, children)

    private val cube = node("cube", null to listOf(64, 32, 40))
    private val cylinder = node("cylinder", "r" to 16, "h" to 40, "\$fn" to 0, "\$fs" to 2, "\$fa" to 12)

    private fun wrapper(name: String, arg: Any, child: BoundsNode) = node(name, null to arg, children = listOf(child))

    private fun cuts(vararg cutters: BoundsNode) =
        probeSuggestions(listOf(node("difference", children = listOf(cube) + cutters)))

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
    fun pathIndicesIncludeBackgroundButPolarityIgnoresIt() {
        val background = node("background", children = listOf(cylinder))
        val nested = node("difference", children = listOf(cylinder, cube))
        val both = node("intersection", children = listOf(cube, cylinder))
        val root = node("difference", children = listOf(background, cube, nested, both))
        val report = probeSuggestions(listOf(cube, node("union", children = listOf(root))))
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
}
