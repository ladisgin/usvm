package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class IdealSpatialTest {
    private val contract = IdealSpatialContract("nonempty", null)
    private val square = listOf(listOf(0, 0), listOf(2, 0), listOf(2, 2), listOf(0, 2))

    private fun prism(
        x: Any = 0, y: Any = 0, z: Any = 0, points: List<*> = square, height: Any = 1,
    ): BoundsNode {
        val profile = BoundsNode("polygon", listOf("points"), listOf(points), emptyList())
        val body = BoundsNode("linear_extrude", listOf("height"), listOf(height), listOf(profile))
        return BoundsNode("translate", listOf("v"), listOf(listOf(x, y, z)), listOf(body))
    }

    private fun pair(a: BoundsNode, b: BoundsNode, limit: Int = 1024): String {
        val shape = BoundsNode("intersection", emptyList<String>(), emptyList<Any>(), listOf(a, b))
        return idealSpatialObservation(listOf(shape), contract, limit)["relation"].asString
    }

    @Test
    fun obliqueBoundaryNeedsStrictSubBoxesAndACommonParameterRange() {
        val points = listOf(listOf(0, 0), listOf(2, 0), listOf(0, 2))
        val box = GeometryBox(listOf(RealInterval(.9, 1.1), RealInterval(.9, 1.1), RealInterval(.2, .3)))
        fun relation(dx: Any, kind: String, limit: Int = 4096): String {
            val required = if (kind == "disjoint_box") BoxRelation.OUTSIDE else BoxRelation.INSIDE
            val probe = IntervalGeometryCheck.Probe(box, required, kind == "intersects_box")
            val contract = IdealSpatialContract(kind, probe)
            return idealSpatialObservation(listOf(prism(x = dx, points = points)), contract, limit)["relation"].asString
        }
        val smallOverlap = RealInterval(-.19, -.18)
        assertEquals("satisfied", relation(smallOverlap, "intersects_box"))
        assertEquals("violated", relation(smallOverlap, "disjoint_box"))
        assertEquals("violated", relation(RealInterval(.18, .19), "contains_box"))
        for (kind in listOf("contains_box", "intersects_box", "disjoint_box"))
            assertEquals("undetermined", relation(RealInterval(-.3, .3), kind))
        assertFailsWith<DiagramBudgetExceeded> { relation(smallOverlap, "intersects_box", 30) }
    }

    @Test
    fun partialCoverageRefutesBothUniversalContractsOnARotatedBox() {
        val cube = BoundsNode("cube", listOf("size", "center"), listOf(4, true), emptyList())
        val body = BoundsNode("rotate", listOf("a"), listOf(45), listOf(cube))
        val box = GeometryBox(listOf(RealInterval(-.1, .1), RealInterval(-.1, .1), RealInterval(1.5, 2.5)))
        fun relation(kind: String, budget: Int): String {
            val expected = if (kind == "disjoint_box") BoxRelation.OUTSIDE else BoxRelation.INSIDE
            val check = IntervalGeometryCheck.Probe(box, expected, kind == "intersects_box")
            return idealSpatialObservation(listOf(body), IdealSpatialContract(kind, check), budget)["relation"].asString
        }
        for (kind in listOf("contains_box", "intersects_box", "disjoint_box")) {
            assertEquals(if (kind == "intersects_box") "satisfied" else "violated", relation(kind, 20))
            assertEquals("undetermined", relation(kind, 2))
        }
    }

    @Test
    fun centeredPrismsCanUseTheCommonInteriorProof() {
        val centered = prism().children.single().copy(labels = listOf("height", "center"), values = listOf(4, true))
        assertEquals("satisfied", pair(centered, centered))
        assertEquals("undetermined", pair(centered, prism(z = 2)))
    }

    @Test
    fun horizontalAndVerticalSeparationAreStrict() {
        val first = prism()
        assertEquals("satisfied", pair(first, prism(1, 1, RealInterval(-.1, .7))))
        assertEquals("violated", pair(first, prism(1, 1, 2)))
        assertEquals("undetermined", pair(first, prism(1, 1, 1)))
        assertEquals("undetermined", pair(first, prism(2, 1)))
        assertEquals("undetermined", pair(first, prism(1, 1, RealInterval(-.1, 1.1))))
        assertEquals("undetermined", pair(first, prism(RealInterval(1.0, 3.0), 1)))
    }

    @Test
    fun aConcaveFanIsNotItsConvexHull() {
        val fan = prism(points = listOf(listOf(0, 0), listOf(4, 0), listOf(1, 1), listOf(0, 4)))
        val small = listOf(listOf(0, 0), listOf(.1, 0), listOf(0, .1))
        assertEquals("satisfied", pair(fan, prism(.2, .2, points = small)))
        assertEquals("undetermined", pair(fan, prism(1.6, 1.6, points = small)))
        assertEquals("violated", pair(fan, prism(2.2, 2.2, points = small)))
        assertFailsWith<UnsupportedOperationException> { pair(fan, prism(points = square + listOf(square[0]))) }
        assertFailsWith<DiagramBudgetExceeded> { pair(fan, prism(), limit = 15) }
    }

    @Test
    fun jointTravelPreservesTheGapOfTwoMovingProfiles() {
        val x = AffineValue.input("x", RealInterval(-8.0, 8.0))
        val offset = requireNotNull(AffineValue.of(2.0001))
        val moved = x.linear("+", offset, x.bounds + offset.bounds, OrderFacts())
        assertEquals("violated", pair(prism(x), prism(moved)))
        assertEquals("undetermined", pair(prism(x), prism(AffineValue.input("y", x.bounds))))
    }

    @Test
    fun irRequiresASingleSpatialContractAndNoNestedChecks() {
        val program = JsonParser.parseString("""{"inputs":{"x":[1]},"idealCsgContract":{"kind":"empty","dimension":3},
            "continuousInputs":{"x":[1,2]},"goal":["op","geom_check",["lit","{}"],["lit",[]]]}""").asJsonObject
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program) }
        program.add("goal", JsonParser.parseString("""["lit",[]]"""))
        program.addProperty("idealResolution", -1)
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program) }
        program.remove("idealResolution")
        program.add("idealZContract", JsonParser.parseString("""{"kind":"bounds","min":[null,null,0],"max":[null,null,1]}"""))
        assertFailsWith<IllegalArgumentException> { CorpusMachine.analyze(program) }
    }
}
