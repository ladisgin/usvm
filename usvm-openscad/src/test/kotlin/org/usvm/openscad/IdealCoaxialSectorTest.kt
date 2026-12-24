package org.usvm.openscad

import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdealCoaxialSectorTest {
    private fun check(angle: RealInterval, removeStock: Boolean = false): JsonObject {
        fun prism(d: Any) = BoundsNode("cylinder", listOf("d", "h", "center", "\$fn"),
            listOf(d, 7, true, 50), emptyList())
        fun group(op: String, vararg parts: BoundsNode) =
            BoundsNode(op, emptyList<String>(), emptyList<Any>(), parts.toList())
        val pin = BoundsNode("rotate", listOf(null), listOf(listOf(0, 0, angle)), listOf(prism(8)))
        val stock = BoundsNode("cube", listOf("size", "center"), listOf(12, true), emptyList())
        val hole = prism(RealInterval(8.0, 8.01))
        val ring = if (removeStock) group("difference", stock, hole, stock) else group("difference", stock, hole)
        val body = group("intersection", pin, ring)
        return idealSpatialObservation(listOf(body), IdealSpatialContract("nonempty", null), 150000)
    }

    @Test
    fun eachQuarterHasACommonBoxEvenAtMaximumClearance() {
        for ((start, end) in listOf(2.0, 2.8, 3.6, 4.4, 5.2).zipWithNext()) {
            val result = check(RealInterval(start, end))
            assertEquals("satisfied", result["relation"].asString)
            val box = result["witnessBox"].asJsonObject
            val low = box["min"].asJsonArray
            val high = box["max"].asJsonArray
            assertTrue((0..2).all { low[it].asDouble < high[it].asDouble })
            // Check the corners independently against the largest hole and
            // the two limiting pin orientations using their supporting lines.
            val half = Math.PI / 50
            for (x in listOf(low[0].asDouble, high[0].asDouble)) {
                for (y in listOf(low[1].asDouble, high[1].asDouble)) {
                    fun support(rotation: Double) = (0 until 50).maxOf { i ->
                        val direction = Math.toRadians(rotation) + (2 * i + 1) * half
                        x * cos(direction) + y * sin(direction)
                    }
                    assertTrue(support(0.0) > 4.005 * cos(half))
                    assertTrue(support(start) < 4 * cos(half))
                    assertTrue(support(end) < 4 * cos(half))
                }
            }
        }
    }

    @Test
    fun midArcAloneCannotProveTheWholeRangeOrSurviveAnExtraCut() {
        for (angle in listOf(RealInterval(2.0, 3.6), RealInterval(3.6, 5.2))) {
            assertEquals("undetermined", check(angle)["relation"].asString)
        }
        assertFalse(check(RealInterval(2.0, 2.8), removeStock = true).has("witnessBox"))
    }

    @Test
    fun asymmetricArcAlsoWorksForAnOddNumberOfSides() {
        fun column(radius: RealInterval) = RegularColumn(5, radius, radius, false, 3.0, true)
        val angle = RealInterval(7.0, 11.0)
        val pin = requireNotNull(column(RealInterval(5.0, 5.1)).rotate(angle))
        val hole = column(RealInterval(5.0, 5.1))
        val box = pin.candidates(hole).first()
        assertEquals(BoxRelation.INSIDE, classifyRotatedSection(box, pin.radius, pin.n, angle) {})
        assertEquals(BoxRelation.OUTSIDE, classifyRotatedSection(box, hole.radius, hole.n, RealInterval(0.0, 0.0)) {})
    }
}
