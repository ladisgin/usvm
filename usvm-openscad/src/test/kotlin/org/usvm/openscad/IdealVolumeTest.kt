package org.usvm.openscad

import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IdealVolumeTest {
    private fun group(op: String, vararg items: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), items.toList())
    private fun cube(side: Any = 2) = BoundsNode("cube", listOf("size"), listOf(side), emptyList())
    private fun shift(x: Any, body: BoundsNode) =
        BoundsNode("translate", listOf("v"), listOf(listOf(x, 0, 0)), listOf(body))

    private fun observe(body: BoundsNode, budget: Int = 10000): JsonObject =
        idealSpatialObservation(listOf(body), IdealSpatialContract("nonempty", null), budget)

    private fun witness(body: BoundsNode): VolumeAxes {
        val result = observe(body)
        assertEquals("satisfied", result["relation"].asString)
        val box = result.getAsJsonObject("witnessBox")
        return List(3) { i ->
            val lo = box.getAsJsonArray("min")[i].asDouble
            val hi = box.getAsJsonArray("max")[i].asDouble
            assertTrue(lo < hi)
            RealInterval(lo, hi)
        }
    }

    private fun uncertain(body: BoundsNode) {
        val result = observe(body)
        assertEquals("undetermined", result["relation"].asString)
        assertTrue(!result.has("witnessBox"))
    }

    @Test
    fun anIntervalCanEraseTheLastWebAndContactsHaveNoCertificate() {
        fun web(x: Any) = group("difference", cube(), shift(-1, cube()), shift(x, cube()))
        val surviving = witness(web(RealInterval(1.00001, 1.1)))
        assertTrue(surviving[0].lower > 1 && surviving[0].upper < 1.00001)
        uncertain(web(RealInterval(.999, 1.1)))
        uncertain(web(1.0))
        uncertain(group("difference", cube(), cube()))
        uncertain(group("intersection", cube(), shift(2, cube())))
        val overlap = witness(group("intersection", cube(), shift(1.999, cube())))
        assertTrue(overlap[0].lower > 1.999 && overlap[0].upper < 2)
    }

    @Test
    fun anUnknownCutterNeedsAnIndependentExclusion() {
        val opaque = group("minkowski", cube(), cube())
        uncertain(group("difference", cube(), opaque))
        uncertain(group("difference", cube(), group("union", shift(5, cube()), opaque)))
        val protected = group("difference", opaque, shift(.5, cube()))
        val box = witness(group("difference", cube(), protected))
        assertTrue(box[0].lower > .5 && box[0].upper < 2)
        uncertain(group("difference", cube(), protected, cube()))
        // Neither end of this hull intersects the stock, but their bridge covers it.
        uncertain(group("difference", cube(), group("hull", shift(-3, cube()), shift(3, cube()))))
    }

    @Test
    fun intervalRotationAndReflectionAreCheckedInTheLocalFrame() {
        val angle = RealInterval(88.0, 92.0)
        val rotation = BoundsNode("rotate", listOf("a", "v"), listOf(angle, null), listOf(cube()))
        val reflected = BoundsNode("scale", listOf("v"), listOf(listOf(-2, 1, 1)), listOf(rotation))
        val box = witness(reflected)
        val local = inverseEuler(listOf(box[0] / RealInterval(-2.0, -2.0), box[1], box[2]),
            listOf(RealInterval(0.0, 0.0), RealInterval(0.0, 0.0), angle))
        assertTrue(local.all { it.lower > 0 && it.upper < 2 })
        assertFailsWith<UnsupportedOperationException> {
            observe(reflected.copy(values = listOf(listOf(1, 0, 1))))
        }
        assertFailsWith<UnsupportedOperationException> { observe(group("union", cube(), group("circle"))) }
    }

    @Test
    fun curvedEnclosuresOnlyCertifyTheInteriorAndExterior() {
        val cylinder = BoundsNode("cylinder", listOf("h", "r", "r1", "r2", "center", "\$fn"),
            listOf(2, null, 1, 1, true, 3), emptyList())
        val sphere = BoundsNode("sphere", listOf("d"), listOf(2), emptyList())
        witness(group("intersection", cylinder, sphere))
        uncertain(group("intersection", sphere, shift(2, cylinder)))
        uncertain(group("difference", sphere, sphere))
        uncertain(group("difference", cylinder, cylinder))
        // The AABB and the circumscribed circle both contain a point at x=-.75.
        // The regular triangle with one vertex at x=1 does not.
        uncertain(group("intersection", cylinder, shift(-.75, cube(.1))))
        assertFailsWith<DiagramBudgetExceeded> { observe(group("union", sphere, cylinder), 2) }
    }
}
