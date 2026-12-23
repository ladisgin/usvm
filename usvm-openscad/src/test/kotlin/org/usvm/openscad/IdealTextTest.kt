package org.usvm.openscad

import com.google.gson.JsonParser
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdealTextTest {
    private val font = "e5b0af421ea2bfbc1ac8d251d647268087ae82786234c57f757d1f0b90fa8b49"

    private fun node(
        op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList(),
    ) = BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun text(value: String, size: Any = 4, vararg options: Pair<String, Any>) =
        node("text", "text" to value, "size" to size, *options)

    private fun raised(profile: BoundsNode, vararg options: Pair<String, Any>) =
        node("translate", "v" to listOf(0, 0, -.3), children = listOf(
            node("linear_extrude", "height" to .6, *options, children = listOf(profile))))

    private val label = text("PIKA V0.03", 4, "halign" to "center", "valign" to "center", "\$fn" to 16)
    private val area = IdealSpatialContract("nonempty", null, dimension = 2)
    private val volume = IdealSpatialContract("nonempty", null)

    private fun observe(body: BoundsNode, contract: IdealSpatialContract = area) =
        idealSpatialObservation(listOf(body), contract, 10000, approvedFont = { font })

    private fun probe(body: BoundsNode, min: String, max: String, kind: String = "contains_box"): String {
        val query = readIdealCsgContract(JsonParser.parseString("""{"kind":"$kind","min":$min,"max":$max}"""))
        return observe(body, query)["relation"].asString
    }

    @Test
    fun bothPolaritiesShareAnInteriorOfTheActualGlyph() {
        // The I follows P. The centred line has advance 710382 after
        // kerning, and vertical extrema -1408 and 97024 in grid units.
        val letter = listOf(-9.7432965625 to -9.2252165625, -1.8675 to 1.95442, -.3 to .3)
        // The planar search can prefer the wider dot after 162117 layout
        // units from centre. Check both axes against the same rectangle.
        val dot = listOf(6.8399353125 to 7.3688553125, -1.8675 to -1.27346)
        for ((body, contract) in listOf(label to area, raised(label) to volume)) {
            val material = observe(body, contract)
            val empty = observe(body, contract.copy(kind = "empty"))
            assertEquals("satisfied", material["relation"].asString)
            assertEquals("violated", empty["relation"].asString)
            assertEquals(font, material["fontSha256"].asString)
            assertEquals(font, empty["fontSha256"].asString)
            if (contract.dimension == 2) assertEquals(2, material["dimension"].asInt)
            val witness = material.getAsJsonObject("witnessBox")
            assertEquals(witness, empty["witnessBox"])
            val lo = witness.getAsJsonArray("min")
            val hi = witness.getAsJsonArray("max")
            assertEquals(contract.dimension, lo.size())
            assertEquals(contract.dimension, hi.size())
            val candidates = if (contract.dimension == 2) listOf(letter, dot) else listOf(letter)
            assertTrue(candidates.any { bounds ->
                (0 until contract.dimension).all { i ->
                    val (a, b) = bounds[i]
                    a < lo[i].asDouble && lo[i].asDouble < hi[i].asDouble && hi[i].asDouble < b
                }
            })
        }
        // Without the A-space kerning the I ends left of -9.37.
        assertEquals("satisfied", probe(label, "[-9.34,-0.1]", "[-9.32,0.1]"))
        assertEquals("satisfied", probe(raised(label), "[-9.55,-0.5,-0.1]", "[-9.40,0.5,0.1]"))
    }

    @Test
    fun theWholeSizeIntervalMustCoverTheProbeInLocalCoordinates() {
        // For a single baseline I, X lies between size*.12817 and size*.25769.
        val moving = text("I", RealInterval(4.0, 5.0))
        assertEquals("satisfied", probe(moving, "[0.75,0.8]", "[0.90,1.2]"))
        assertEquals("undetermined", probe(moving, "[0.55,0.8]", "[0.60,1.2]"))
        assertEquals("satisfied", probe(text("I"), "[0.55,0.8]", "[0.60,1.2]"))
        val right = text("I", 4, "halign" to "right")
        assertEquals("satisfied", probe(right, "[-0.87,1]", "[-0.63,2]"))
        val top = text("I", 4, "valign" to "top")
        assertEquals("satisfied", probe(top, "[0.65,-2]", "[0.85,-1]"))
        val scaled = node("scale", "v" to listOf(-2, 3), children = listOf(moving))
        assertEquals("satisfied", probe(scaled, "[-1.8,2.4]", "[-1.5,3.6]"))
        val wide = text("I", RealInterval(1.0, 4.0))
        assertEquals("undetermined", observe(wide)["relation"].asString)
    }

    @Test
    fun anInteriorCertificateDoesNotEncloseTheStringOrSurviveSubtraction() {
        val plate = node("cube", "size" to 40, "center" to true)
        val letters = raised(label)
        fun pair(op: String, a: BoundsNode, b: BoundsNode) = node(op, children = listOf(a, b))
        val cut = pair("difference", plate, letters)
        val common = pair("intersection", plate, letters)
        val lo = "[-9.55,-0.5,-0.1]"
        val hi = "[-9.40,0.5,0.1]"
        assertEquals("satisfied", probe(common, lo, hi))
        assertEquals("violated", probe(cut, lo, hi, "intersects_box"))
        assertEquals("satisfied", probe(cut, lo, hi, "disjoint_box"))
        assertEquals("undetermined", observe(pair("difference", letters, plate), volume)["relation"].asString)
        // The first letter P is outside the I rectangle. It can still cut the plate.
        val first = "[-13.35,-0.5,-0.1]"
        val last = "[-13.25,0.5,0.1]"
        assertEquals("undetermined", probe(letters, first, last, "disjoint_box"))
        assertEquals("undetermined", probe(cut, first, last))
        assertEquals("satisfied", probe(letters, "[-0.25,-0.25,0.4]", "[0.25,0.25,0.5]", "disjoint_box"))
    }

    @Test
    fun missingOrDifferentFontAndUnsupportedLayoutsSupplyNoProof() {
        for (result in listOf(idealSpatialObservation(listOf(label), area, 10000),
            idealSpatialObservation(listOf(label), area, 10000, approvedFont = { "0".repeat(64) }))) {
            assertEquals("undetermined", result["relation"].asString)
            assertFalse(result.has("witnessBox"))
        }
        for (body in listOf(text(""), text("   "), text("."), text("ABC"), text("IΩ"),
            text("I", .05), text("I", 257), text("I", 4, "font" to "Other"),
            text("I", 4, "direction" to "rtl"), text("I", 4, "spacing" to 2),
            text("I", 4, "valign" to "unknown"))) {
            val result = observe(body)
            assertEquals("undetermined", result["relation"].asString, body.toString())
            assertFalse(result.has("witnessBox") || result.has("emptyProof"))
        }
        for (body in listOf(raised(label, "twist" to 15), raised(label, "scale" to 2))) {
            assertEquals("undetermined", observe(body, volume)["relation"].asString)
        }
    }

    @Test
    fun textLayoutSharesTheTraversalBudget() {
        assertFailsWith<DiagramBudgetExceeded> {
            idealSpatialObservation(listOf(text("I".repeat(48))), area, 10, approvedFont = { font })
        }
    }
}
