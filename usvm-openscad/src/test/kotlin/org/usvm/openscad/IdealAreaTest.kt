package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IdealAreaTest {
    private fun group(op: String, vararg children: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), children.toList())
    private fun square(size: Any) = BoundsNode("square", listOf("size"), listOf(size), emptyList())
    private fun shift(x: Any, body: BoundsNode) =
        BoundsNode("translate", listOf("v"), listOf(listOf(x, 0)), listOf(body))
    private val area = IdealSpatialContract("nonempty", null, dimension = 2)
    private fun observe(node: BoundsNode) = idealSpatialObservation(listOf(node), area, 10000)
    private fun query(body: BoundsNode, json: String, assets: Map<String, ByteArray> = emptyMap()): String {
        val contract = readIdealCsgContract(JsonParser.parseString(json))
        val result = idealSpatialObservation(listOf(body), contract, 10000, assets)
        assertEquals(2, result["dimension"].asInt)
        return result["relation"].asString
    }

    @Test
    fun areaNeedsTwoPositiveSidesEvenForAnIntervalOfThinWebs() {
        fun web(t: Any) = group("difference", square(2), shift(-1, square(2)), shift(t, square(2)))
        val box = observe(web(RealInterval(1.00001, 1.1))).getAsJsonObject("witnessBox")
        val min = box.getAsJsonArray("min")
        val max = box.getAsJsonArray("max")
        assertEquals(2, min.size())
        assertEquals(2, max.size())
        assertTrue(min[0].asDouble > 1 && max[0].asDouble < 1.00001)
        assertTrue((0..1).all { min[it].asDouble < max[it].asDouble })
        assertEquals("undetermined", observe(web(RealInterval(.999, 1.1)))["relation"].asString)
        assertEquals("undetermined", observe(web(1))["relation"].asString)
    }

    @Test
    fun anOpaqueMaskCannotBeIgnoredOrMistakenForAnEmptyProfile() {
        for (mask in listOf(group("text"), square(-1), square(RealInterval(0.0, 3.0)))) {
            val result = observe(group("difference", square(2), mask))
            assertEquals("undetermined", result["relation"].asString)
            assertTrue(!result.has("emptyProof") && !result.has("witnessBox"))
            val protected = group("difference", mask, shift(.5, square(2)))
            assertEquals("satisfied", observe(group("difference", square(2), protected))["relation"].asString)
        }
        val empty3d = BoundsNode("cylinder", listOf("h"), listOf(0), emptyList())
        assertFailsWith<UnsupportedOperationException> { observe(empty3d) }
        assertFailsWith<UnsupportedOperationException> { observe(group("union", empty3d, square(2))) }
        assertFailsWith<DiagramBudgetExceeded> { idealSpatialObservation(listOf(square(2)), area, 1) }
    }

    @Test
    fun aDiagonalSeparatesAnExteriorBoxAndCutsOnlyOneCornerOfAnother() {
        val points = listOf(listOf(0, 0), listOf(4, 0), listOf(0, 4))
        for (vertices in listOf(points, points.reversed())) {
            val triangle = BoundsNode("polygon", listOf("points"), listOf(vertices), emptyList())
            assertEquals("satisfied", query(triangle,
                """{"kind":"disjoint_box","min":[2.5,2],"max":[3,3]}"""))
            assertEquals("satisfied", query(triangle,
                """{"kind":"intersects_box","min":[1.99,1.99],"max":[3,3]}"""))
            assertEquals("violated", query(triangle,
                """{"kind":"contains_box","min":[1,1],"max":[2.01,2.01]}"""))
        }
    }

    @Test
    fun coincidentDimensionsMustHaveTheSameRoundedSource() {
        val x = AffineValue.input("x", RealInterval(1.0, 2.0))
        val y = AffineValue.input("y", x.bounds)
        val body = square(listOf(x, 1))
        val fill = """{"kind":"contains_box","min":[-0.5,0.1],"max":[0,0.8]}"""
        val clear = """{"kind":"disjoint_box","min":[0,0.1],"max":[0.5,0.8]}"""
        for (contract in listOf(fill, clear)) {
            assertEquals("satisfied", query(shift(x.negated(), body), contract))
            assertEquals("undetermined", query(shift(y.negated(), body), contract))
            assertEquals("undetermined", query(shift(x.negated().bounds, body), contract))
        }
    }

    @Test
    fun reflectionAndNestedTranslationsPreserveTheLastBitAtContact() {
        val square = square(1)
        val probe = """{"kind":"contains_box","min":[-1,0.25],"max":[-0.75,0.75]}"""
        val edge = """{"kind":"intersects_box","min":[-1.5,0.25],"max":[-1,0.75]}"""
        for (normal in listOf(1, -3)) {
            fun reflected(delta: Double) = BoundsNode("mirror", listOf("v"), listOf(listOf(normal, 0)),
                listOf(shift(4096, shift(delta, shift(-4096, square)))))
            assertEquals("satisfied", query(reflected(0.0), probe))
            assertEquals("violated", query(reflected(0.0), edge))
            // Both gaps are lost by summing the translations in binary64.
            assertEquals("violated", query(reflected(-Math.ulp(1.0)), probe))
            assertEquals("satisfied", query(reflected(Math.ulp(1.0)), edge))
        }
    }

    @Test
    fun expandingAnImportedProfileLosesItsOldExteriorTest() {
        val data = """<svg xmlns="http://www.w3.org/2000/svg" width="10mm" height="10mm">
            <path d="M1 1L3 1 3 3 1 3z"/></svg>"""
        val assets = mapOf("a.svg" to data.toByteArray())
        val leaf = BoundsNode("import", listOf("file", "center"), listOf("a.svg", true), emptyList())
        val expanded = BoundsNode("offset", listOf("delta"), listOf(1), listOf(leaf))
        val outside = """{"kind":"disjoint_box","min":[1.1,-0.2],"max":[1.2,0.2]}"""
        assertEquals("satisfied", query(leaf, outside, assets))
        assertEquals("undetermined", query(expanded, outside, assets))
        assertEquals("satisfied", query(expanded, """{"kind":"nonempty","dimension":2}""", assets))
    }
}
