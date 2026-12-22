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
    fun renderPreservesCutterPolarityPathAndNodeBudget() {
        val inner = node("difference", children = listOf(cylinder, cube))
        val wrapped = node("render", children = listOf(inner))
        val report = cuts(wrapped)
        assertEquals(6, report["visited"].asInt)
        assertEquals(4, report["maxDepth"].asInt)
        assertEquals(2, report.getAsJsonArray("pairs").size())
        assertEquals("cylinder", report.pair(0)["operator"].asString)
        assertEquals("[0,1,0,0]", report.pair(0)["path"].toString())
        checkBox(report.pair(0), "inner", "[-1,-1,1]", "[1,1,3]")

        val root = probeSuggestions(listOf(wrapped), maxNodes = 4)
        assertEquals("cube", root.pair(0)["operator"].asString)
        assertEquals("[0,0,1]", root.pair(0)["path"].toString())
        assertFailsWith<DiagramBudgetExceeded> { probeSuggestions(listOf(wrapped), maxNodes = 3) }
    }

    @Test
    fun renderRequiresOneChildAndNoArguments() {
        val report = cuts(
            node("render"), node("render", children = listOf(cylinder, cube)),
            wrapper("render", 2, cylinder), node("render", "convexity" to 2, children = listOf(cylinder)),
            node("render", children = listOf(wrapper("rotate", 45, cylinder))), cube,
        )
        assertEquals(JsonParser.parseString("""{"render":4,"rotate":1}"""), report["skippedByOperator"])
        assertEquals(2, report.getAsJsonArray("pairs").size())
        assertEquals("[0,6]", report.pair(0)["path"].toString())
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

    private fun radial(vararg cutters: BoundsNode) =
        probeSuggestions(listOf(node("difference", children = listOf(cube) + cutters)), 100, radial = true)

    @Test
    fun radialBoxesUseLocalDirectionsAndMidHeight() {
        val tool = node("cylinder", "r" to 16, "h" to 40, "\$fn" to 10)
        val report = radial(cube, node("cylinder", "r1" to 3, "r2" to 2), tool)
        assertEquals(listOf("x-", "x+", "y-", "y+"), report.getAsJsonArray("pairs").map { it.asJsonObject["cap"].asString })
        assertEquals("[0,3]", report.pair(0)["path"].toString())
        checkBox(report.pair(0), "inner", "[-15,-1,19]", "[-13,1,21]")
        checkBox(report.pair(1), "outer", "[17,-1,19]", "[19,1,21]")
        checkBox(report.pair(2), "outer", "[-1,-19,19]", "[1,-17,21]")
        checkBox(report.pair(3), "inner", "[-1,13,19]", "[1,15,21]")
        val reflected = radial(wrapper("scale", listOf(-2, 1, 1), tool))
        checkBox(reflected.pair(0), "inner", "[26,-1,19]", "[30,1,21]")
    }

    @Test
    fun radialOffsetsUseTheWorldNormalAndScaleAllThreeDimensions() {
        // h < r: the local outer box spans 1.5 to 2.5 beyond the nominal wall.
        val tool = node("cylinder", "r" to 16, "h" to 8)
        val rows = listOf(listOf(0, 0.5, 0, 4), listOf(0, 0, 2, -1), listOf(-4, 0, 0, 10))
        val placed = wrapper("multmatrix", rows, tool)
        val roots = listOf(node("difference", children = listOf(cube, placed)))
        val original = radial(placed)
        val report = probeSuggestions(roots, 100, radial = true, offsets = RadialOffsets(scale = 0.5, wallThickness = 5.0))
        for (i in 0..3) assertEquals(original.pair(i)["inner"], report.pair(i)["inner"])
        // Local +X points along world -Z. The cap reduces the scale to 2.5 / 10.
        checkBox(report.pair(1), "outer", "[3.9375,6.75,-56.5]", "[4.0625,7.25,-55.5]")
        // Local +Y points along world +X. Here the requested scale is tighter.
        checkBox(report.pair(3), "outer", "[12.375,6.5,9]", "[12.625,7.5,11]")
    }

    @Test
    fun roundedOuterBoxesCannotTouchTheCutOrLeavePartialGroups() {
        // At 2^50 the positive X spacing is 0.25. A 0.125 gap rounds to zero.
        val shifted = wrapper("translate", listOf(1125899906842624.0, 0, 0), cylinder)
        val roots = listOf(node("difference", children = listOf(cube, shifted, cylinder)))
        val report = probeSuggestions(roots, 100, radial = true, offsets = RadialOffsets(scale = 0.125))
        assertEquals(1, report["skipped"].asInt)
        assertEquals(4, report.getAsJsonArray("pairs").size())
        assertEquals("[0,2]", report.pair(0)["path"].toString())
        val collapsed = probeSuggestions(roots, 100, radial = true, offsets = RadialOffsets(wallThickness = 1e-30))
        assertEquals(2, collapsed["skipped"].asInt)
        assertEquals(0, collapsed.getAsJsonArray("pairs").size())
    }

    @Test
    fun radialOffsetIrRequiresFiniteNumbersAndEnabledRadialProbes() {
        val base = """{"inputs":{},"goal":["lit",true],"observation":"suggest_probes"}"""
        for (field in listOf("radialScale", "radialWallThickness")) {
            val program = JsonParser.parseString(base).asJsonObject
            program.addProperty(field, 1.0)
            assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
            program.addProperty("radialProbes", false)
            assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
            program.addProperty("radialProbes", true)
            validateMachineIr(program)
            for (bad in listOf("0", "-1", "1e999", "\"0.5\"", "true", "null")) {
                program.add(field, JsonParser.parseString(bad))
                assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
            }
            program.addProperty(field, 1.5)
            if (field == "radialScale") assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
            else validateMachineIr(program)
        }
    }

    @Test
    fun coarseOrUnknownFacetingMovesInnerBoxesCloserToAxis() {
        for (fn in listOf(0, 3, 9, 10, 256, 257)) {
            val tool = node("cylinder", "h" to 40, "center" to true, "d1" to 32, "d2" to 32, "\$fn" to fn)
            val pair = radial(tool).pair(1)
            val x = if (fn in 10..256) 14 else 6
            checkBox(pair, "inner", "[${x-1},-1,-1]", "[${x+1},1,1]")
            checkBox(pair, "outer", "[17,-1,-1]", "[19,1,1]")
        }
        for (r in listOf(1.0 / 2097152, 1.0 / 1048576)) {
            val inner = radial(node("cylinder", "r" to r, "\$fn" to 32)).pair(1).getAsJsonObject("inner")
            val left = inner.getAsJsonArray("min")[0].asDouble
            assertEquals(if (r < 1.0 / 1048576) 5.0 else 13.0, left * 16 / r)
        }
    }

    @Test
    fun nearEndWallSamplesFollowTheLocalAxisIncludingWhenReversed() {
        val cut = wrapper("rotate", listOf(90, 0, 0), wrapper("scale", listOf(1, 1, 2), cylinder))
        val roots = listOf(node("difference", children = listOf(cube, cut)))
        fun at(position: String) = probeSuggestions(roots, 100, radial = true,
            offsets = RadialOffsets(position = position)).pair(1)
        assertEquals(radial(cut).pair(1), at("middle"))
        checkBox(at("lower"), "outer", "[17,-6,-1]", "[19,-2,1]")
        checkBox(at("upper"), "outer", "[17,-78,-1]", "[19,-74,1]")
        checkBox(at("lower"), "inner", "[5,-6,-1]", "[7,-2,1]")
        val short = node("cylinder", "r" to 16, "h" to 4, "center" to true)
        val result = probeSuggestions(listOf(node("difference", children = listOf(cube, short))),
            100, radial = true, offsets = RadialOffsets(scale = .5, position = "upper"))
        checkBox(result.pair(1), "outer", "[16.875,-0.125,1.375]", "[17.125,0.125,1.625]")
    }

    @Test
    fun nearEndModeRejectsCollapsedOrUnknownPositions() {
        val long = node("cylinder", "r" to 1, "h" to 1e20)
        val result = probeSuggestions(listOf(node("difference", children = listOf(cube, long))),
            100, radial = true, offsets = RadialOffsets(position = "upper"))
        assertEquals(1, result["skipped"].asInt)
        val translated = wrapper("translate", listOf(0, 0, 9007199254740992.0), cylinder)
        val rounded = probeSuggestions(listOf(node("difference", children = listOf(cube, translated))),
            100, radial = true, offsets = RadialOffsets(position = "lower"))
        assertEquals(1, rounded["skipped"].asInt)
        assertEquals(0, rounded.getAsJsonArray("pairs").size())
        val program = JsonParser.parseString("""{"inputs":{},"goal":["lit",true],"observation":"suggest_probes"}""").asJsonObject
        program.addProperty("radialPosition", "lower")
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
        program.addProperty("radialProbes", true)
        validateMachineIr(program)
        program.addProperty("radialPosition", "start")
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
    }

    @Test
    fun automaticRadialChoiceUsesLocalProportionsPerCutter() {
        val tool = node("cylinder", "r" to 16, "h" to 256)
        val flipped = wrapper("scale", listOf(2, 1, -0.5), tool)
        val short = node("cylinder", "r" to 16, "h" to Math.nextDown(256.0))
        val centered = node("cylinder", "r" to 16, "h" to 512, "center" to true)
        val roots = listOf(node("difference", children = listOf(cube, flipped, short, centered, tool, cylinder)))
        val result = probeSuggestions(roots, 100, radial = true, offsets = RadialOffsets(auto = true))
        assertTrue(result["truncated"].asBoolean)
        assertEquals(16, result.getAsJsonArray("pairs").size())
        for ((i, position) in listOf("lower", "middle", "middle", "lower").withIndex()) {
            for (side in 0..3) {
                val choice = result.pair(4 * i + side).getAsJsonObject("radialChoice")
                assertEquals(position, choice["position"].asString)
                assertEquals(i == 2, choice["centered"].asBoolean)
                assertEquals(.25, choice["scale"].asDouble)
            }
        }
        checkBox(result.pair(1), "outer", "[32.5,-0.25,-1.125]", "[33.5,0.25,-0.875]")
        checkBox(result.pair(1), "inner", "[10,-1,-1.5]", "[14,1,-0.5]")
        checkBox(result.pair(9), "outer", "[16.25,-0.25,-0.25]", "[16.75,0.25,0.25]")
        assertFalse(radial(tool).pair(1).has("radialChoice"))
    }

    @Test
    fun automaticOffsetsRequireRadialModeAndExcludeManualIrFields() {
        val program = JsonParser.parseString("""{"inputs":{},"goal":["lit",true],"observation":"suggest_probes"}""").asJsonObject
        program.addProperty("radialAuto", true)
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
        program.addProperty("radialProbes", true)
        validateMachineIr(program)
        for (field in listOf("radialScale", "radialWallThickness", "radialPosition")) {
            if (field == "radialPosition") program.addProperty(field, "middle") else program.addProperty(field, 1)
            assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
            program.remove(field)
        }
        program.addProperty("radialAuto", "true")
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
    }

    @Test
    fun radialGroupsAreAtomicAndCountAllFourReportedPaths() {
        val invalid = wrapper("translate", listOf(0, 1e30, 0), cylinder)
        val exact = radial(invalid, *Array(4) { cylinder })
        assertEquals(1, exact["skipped"].asInt)
        assertFalse(exact["truncated"].asBoolean)
        assertEquals(16, exact.getAsJsonArray("pairs").size())
        assertTrue(radial(*Array(5) { cylinder })["truncated"].asBoolean)
        val geometry = GeometryExecution(5000, 1, radialProbes = true)
        var tree = geometry.shape("difference", geometry.shape("cube") + geometry.shape("cylinder"))
        repeat(4094) { tree = geometry.shape("union", tree) }
        val budget = ProbePathBudget()
        repeat(2) { geometry.trackingFrame(tree, mutableMapOf(), budget) }
        val failure = assertFailsWith<DiagramBudgetExceeded> {
            geometry.trackingFrame(tree, mutableMapOf(), budget)
        }
        assertEquals("Probe report exceeds 32768 path indices", failure.message)
    }

    @Test
    fun machineRejectsRadialModeWithoutProbeObservation() {
        val program = JsonParser.parseString("""{"inputs":{},"goal":["lit",true],"radialProbes":true}""").asJsonObject
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
        program.addProperty("observation", "csg_complexity")
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
        program.addProperty("observation", "suggest_probes")
        validateMachineIr(program)
        program.addProperty("radialProbes", "true")
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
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
    fun signedSlotsRequireTrackingAndBooleanFlag() {
        val program = JsonParser.parseString("""{"inputs":{"n":[1,2]},"goal":["lit",true],"trackSignedSlots":true}""")
            .asJsonObject
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
        program.addProperty("observation", "track_probes")
        validateMachineIr(program)
        program.addProperty("trackSignedSlots", "true")
        assertFailsWith<IllegalArgumentException> { validateMachineIr(program) }
    }

    @Test
    fun signedSlotsRequireCompleteUniqueSeriesEvenOutsideTheReportedPairs() {
        val geometry = GeometryExecution(100, 1, trackSignedSlots = true)
        fun tool(x: Int, other: Any? = -x, index: Int = 0): List<Any> {
            val values = if (index == 0) listOf(x, other) else listOf(other, x)
            val frame = listOf("for", "x.scad", 0, 0, "x.scad", 0, "x", x, index, values)
            return geometry.node(listOf("cylinder", emptyList<Any>(), emptyList<Any>(), emptyList<Any>(), listOf(frame)))
        }
        fun track(vararg groups: List<Any>): JsonObject {
            val choices = JsonParser.parseString(groups.indices.toList().toString()).asJsonArray
            val tracking = ProbeTracking(0, "n", choices, trackSignedSlots = true)
            groups.forEachIndexed { i, tools ->
                tracking.record(i, geometry.shape("difference", geometry.shape("cube") + tools), geometry)
            }
            return requireNotNull(tracking.report())
        }
        fun JsonObject.match() = getAsJsonArray("comparisons")[0].asJsonObject.getAsJsonArray("matches")[0].asJsonObject
        assertEquals("signed_slot", track(tool(1), tool(2)).match()["basis"].asString)
        assertEquals("exact", track(tool(1), tool(1, index = 1)).match()["basis"].asString)
        assertEquals("exact", track(tool(1), tool(1, other = null)).match()["basis"].asString)
        assertEquals("unobserved", track(tool(1), tool(2), emptyList()).match()["state"].asString)
        for (mixed in listOf(track(tool(1), emptyList(), tool(2) + tool(3)),
                             track(tool(1), tool(2) + tool(3), emptyList()))) {
            for (comparison in mixed.getAsJsonArray("comparisons")) {
                assertEquals("ambiguous", comparison.asJsonObject.getAsJsonArray("matches")[0]
                    .asJsonObject["state"].asString)
            }
        }

        val filler = List(7) { geometry.shape("cube").single() }
        val duplicate = track(tool(1), tool(2) + filler + tool(3))
        val frame = duplicate.getAsJsonArray("frames")[1].asJsonObject
        assertTrue(frame["truncated"].asBoolean)
        assertEquals(1, frame.pair(0)["occurrences"].asInt)
        assertEquals(2, frame.pair(0).getAsJsonObject("slot")["occurrences"].asInt)
        assertEquals("ambiguous", duplicate.match()["state"].asString)
        // The hidden iteration has the reference value at another position.
        val hiddenExact = track(tool(1), tool(2) + filler + tool(1, index = 1))
        assertEquals("ambiguous", hiddenExact.match()["state"].asString)
        assertFalse(hiddenExact.match().has("basis"))
    }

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
