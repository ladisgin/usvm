package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class IdealPlateGenusTest {
    private fun node(name: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(name, args.map { it.first }, args.map { it.second }, children)

    private val outer = node("square", "size" to listOf(20, 10))
    private val square = node("square", "size" to 2, "center" to true)
    private val circle = node("circle", "d" to RealInterval(1.5, 2.0), "\$fn" to 16)

    private fun at(x: Any, cut: BoundsNode = square) =
        node("translate", "v" to listOf(x, 5), children = listOf(cut))

    private fun plate(vararg cuts: BoundsNode, height: Any = RealInterval(1.0, 2.0)) =
        node("linear_extrude", "height" to height, children = listOf(
            node("difference", children = listOf(outer) + cuts)))

    private fun assess(plate: BoundsNode, value: Int, limit: Int = 1024) = idealSpatialObservation(
        listOf(plate), readIdealCsgContract(JsonParser.parseString("""{"kind":"genus","value":$value}""")), limit
    )

    @Test
    fun separatedProfilesCertifyGenusOnTheEntireInterval() {
        val cuts = node("union", children = listOf(at(RealInterval(3.0, 7.0)), at(15, circle)))
        assertEquals("satisfied", assess(plate(), 0)["relation"].asString)
        val result = assess(plate(cuts), 2)
        assertEquals("satisfied", result["relation"].asString)
        assertEquals(2, result["genus"].asInt)
        assertEquals("violated", assess(plate(cuts), 1)["relation"].asString)
        assertFailsWith<DiagramBudgetExceeded> { assess(plate(cuts), 2, limit = 2) }
    }

    @Test
    fun noCountAcrossContactOrVanishingDimensions() {
        val cases = listOf(
            plate(at(1)), plate(at(5), at(7, circle)), plate(at(5), at(5)),
            plate(at(RealInterval(2.0, 19.0))), plate(height = RealInterval(0.0, 1.0)),
            plate(at(5, node("square", "size" to RealInterval(0.0, 1.0)))),
        )
        for (shape in cases) {
            val result = assess(shape, 0)
            assertEquals("undetermined", result["relation"].asString)
            assertFalse(result.has("genus"))
        }
    }

    @Test
    fun unsupportedShapesAndMalformedContractsDoNotPass() {
        assertFailsWith<UnsupportedOperationException> { assess(plate(at(5, node("circle", "r" to 1))), 1) }
        assertFailsWith<UnsupportedOperationException> {
            assess(node("linear_extrude", "height" to 1, "twist" to 15, children = listOf(outer)), 0)
        }
        for (value in listOf("-1", "1.5", "true", "2147483648", "\"1\"")) {
            assertFailsWith<IllegalArgumentException> {
                readIdealCsgContract(JsonParser.parseString("""{"kind":"genus","value":$value}"""))
            }
        }
    }
}
