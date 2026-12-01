package org.usvm.openscad

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OuterBoundsTest {
    private val geometry = GeometryExecution(100, 1, continuousSearch = true) { _, _ -> error("unexpected render") }
    private fun shape(name: String, labels: List<Any?> = emptyList(), args: List<Any?> = emptyList(),
                      children: List<Any> = emptyList()) = geometry.node(listOf(name, labels, args, children))
    private fun query(z: Double, shape: List<Any>) =
        listOf("""{"kind":"bounds","min":[null,null,null],"max":[null,null,$z],"tolerance":0.001}""", shape)

    @Test
    fun anEmptyTranslatedSummandCanDisappearAndAnEnclosureCannotProvePassage() {
        val cube = shape("cube", listOf("size"), listOf(2))
        val cut = shape("difference", children = cube + cube)
        val shifted = shape("translate", listOf("v"), listOf(listOf(0, 0, -10)), cut)
        val sum = shape("minkowski", children = cube + shifted)
        assertFailsWith<IntervalRefinement> { geometry.check(query(2.0, sum), proposeCandidate = true) }
        assertEquals(OuterBoundsMiss, geometry.check(query(20.0, sum), proposeCandidate = true))
        // A subsequent use of the same geometry as a Boolean must remain unresolved.
        assertFailsWith<IntervalRefinement> { geometry.check(query(20.0, sum)) }
        val unsupported = shape("sphere", listOf("r"), listOf(1))
        assertFailsWith<IntervalRefinement> { geometry.check(query(20.0, unsupported), proposeCandidate = true) }
        assertEquals(0, geometry.evaluations)
    }

    @Test
    fun onlyTheDirectPositivePostconditionCanSuggestAnInputForReplay() {
        val cube = """["op","geom_node",["lit","cube"],["lit",["size"]],["vec",["var","r"]],["lit",[]]]"""
        val hull = """["op","geom_node",["lit","hull"],["lit",[]],["lit",[]],$cube]"""
        val check = """["op","geom_check",["lit","{\"kind\":\"bounds\",\"min\":[null,null,null],\"max\":[null,null,8]}"],$hull]"""
        fun analyze(goal: String): JsonObject = CorpusMachine.analyze(JsonParser.parseString(
            """{"inputs":{"r":[1]},"continuousInputs":{"r":[1,2]},"intervalMaxBoxes":1,"goal":$goal}"""
        ).asJsonObject)
        val direct = analyze("""["let",[], $check]""")
        assertEquals("candidate", direct["status"].asString, direct.toString())
        assertEquals("outer_geometry_bounds", direct["candidateBasis"].asString)
        assertEquals(0, direct["metrics"].asJsonObject["geometryEvaluations"].asInt)
        for (nested in listOf("""["op","!",$check]""", """["op","==",$check,["lit",false]]""")) {
            val report = analyze(nested)
            assertTrue(report["status"].asString in setOf("budget_exhausted", "inconclusive"), report.toString())
            assertFalse(report.has("candidateBasis"))
        }
    }
}
