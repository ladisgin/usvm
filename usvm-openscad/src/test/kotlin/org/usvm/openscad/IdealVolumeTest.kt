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
    private fun cylinder(vararg args: Pair<String, Any?>) =
        BoundsNode("cylinder", args.map { it.first }, args.map { it.second }, emptyList())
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
        assertTrue(!result.has("emptyProof"))
    }

    private fun empty(body: BoundsNode, reason: String = "empty_operands") {
        val result = observe(body)
        assertEquals("violated", result["relation"].asString)
        assertEquals(reason, result["emptyProof"].asString)
        assertTrue(!result.has("witnessBox"))
    }

    @Test
    fun anIntervalCanEraseTheLastWebAndContactsHaveNoCertificate() {
        fun web(x: Any) = group("difference", cube(), shift(-1, cube()), shift(x, cube()))
        val surviving = witness(web(RealInterval(1.00001, 1.1)))
        assertTrue(surviving[0].lower > 1 && surviving[0].upper < 1.00001)
        uncertain(web(RealInterval(.999, 1.1)))
        uncertain(web(1.0))
        empty(group("difference", cube(), cube()))
        uncertain(group("intersection", cube(), shift(2, cube())))
        val overlap = witness(group("intersection", cube(), shift(1.999, cube())))
        assertTrue(overlap[0].lower > 1.999 && overlap[0].upper < 2)
    }

    @Test
    fun anUnknownCutterNeedsAnIndependentExclusion() {
        val opaque = BoundsNode("linear_extrude", listOf("height"), listOf(2), listOf(group("text")))
        uncertain(group("difference", cube(), opaque))
        uncertain(group("difference", cube(), group("union", shift(5, cube()), opaque)))
        val protected = group("difference", opaque, shift(.5, cube()))
        val box = witness(group("difference", cube(), protected))
        assertTrue(box[0].lower > .5 && box[0].upper < 2)
        empty(group("difference", cube(), protected, cube()))
        uncertain(group("difference", cube(), protected, shift(-1, cube(4))))
        // Neither end of this hull intersects the stock, but their bridge covers it.
        uncertain(group("difference", cube(), group("hull", shift(-3, cube()), shift(3, cube()))))
    }

    @Test
    fun namedConeEndsFollowTheHeightAndNotTheArgumentOrder() {
        val bottom = cylinder("r2" to 0, "r1" to 1, "h" to 2, "center" to true, "\$fn" to 8)
        val top = cylinder("d2" to 2, "d1" to 0, "h" to 2, "center" to true, "\$fn" to 8)
        val low = listOf(RealInterval(.5, .55), RealInterval(0.0, .05), RealInterval(-.8, -.7))
        val high = low.take(2) + RealInterval(.7, .8)
        for ((body, wide, narrow) in listOf(Triple(bottom, low, high), Triple(top, high, low))) {
            witness(body)
            val cone = requireNotNull(volumePrimitive(body))
            assertTrue(cone.outer[0].upper in 1.0..1.00000001)
            assertEquals(BoxRelation.INSIDE, cone.classify(wide))
            assertTrue(cone.classify(narrow) != BoxRelation.INSIDE)
            val atCap = List(2) { RealInterval(-.01, .01) } + RealInterval(-1.0, -.99)
            assertTrue(cone.classify(atCap) != BoxRelation.INSIDE)
            uncertain(group("difference", body, body))
        }
        val moving = cylinder("h" to RealInterval(2.0, 2.2), "r1" to RealInterval(0.0, .1), "r2" to 1)
        val box = witness(moving)
        assertTrue(box[2].lower > 0 && box[2].upper < 2)
    }

    @Test
    fun emptySolidsRetainTheirPositionsInBooleanOperations() {
        val stock = shift(5, cube())
        val emptyBodies = listOf(
            cube(listOf(2, 0, 2)), cube(RealInterval(-2.0, -.1)),
            cylinder("r1" to 0, "r2" to 0), cylinder("r1" to -1, "r2" to 1),
            cylinder("r1" to 1, "r2" to -1), cylinder("h" to 0, "r" to 1),
            BoundsNode("sphere", listOf("r"), listOf(-1), emptyList()),
        )
        for (zero in emptyBodies) {
            empty(zero)
            empty(group("difference", zero, stock))
            witness(group("difference", stock, zero))
            empty(group("intersection", zero, stock))
            empty(group("intersection", stock, zero))
            witness(group("union", zero, stock))
            witness(group("hull", stock, zero))
            empty(shift(2, group("hull", zero, cube(0))))
            empty(group("minkowski", zero, cube(0)))
        }
    }

    @Test
    fun onlyCompletedSelectedGroupsCanBeStructurallyEmpty() {
        val absent = group("union")
        val trace = group("union", absent, shift(1, absent))
        empty(trace, "empty_groups")
        witness(group("union", trace, cube()))
        assertFailsWith<UnsupportedOperationException> { observe(group("background", cube())) }
        assertFailsWith<UnsupportedOperationException> { observe(group("intersection", absent, cube())) }
        assertFailsWith<UnsupportedOperationException> { observe(group("difference", absent, cube())) }
        assertFailsWith<DiagramBudgetExceeded> { observe(trace, 2) }
    }

    @Test
    fun undefinedOrPossiblyDegenerateDimensionsAreNotEmptyCutters() {
        val possible = RealInterval(-.1, .1)
        for (mask in listOf(
            cube(listOf(2, null, -1)), cube(listOf(0, 2, null)), cube(possible),
            cylinder("h" to 0, "r" to null), cylinder("r1" to 0, "r2" to null),
            cylinder("r1" to 0, "r2" to 1, "d" to 2), cylinder("r1" to possible, "r2" to 1),
            cylinder("h" to possible, "r" to 1), cylinder("r" to RealInterval(0.0, 1.0)),
        )) {
            assertFailsWith<UnsupportedOperationException> { observe(group("difference", cube(), mask)) }
        }
    }

    @Test
    fun aMinkowskiProofUsesTheTranslatedProbeAndChecksEverySummand() {
        val sum = group("minkowski", cube(), cube(), cube())
        assertTrue(witness(sum).all { it.lower > 0 && it.upper < 6 })
        uncertain(group("difference", cube(), sum))
        uncertain(group("intersection", shift(6, cube()), sum))
        witness(group("difference", shift(7, cube()), sum))
        assertFailsWith<DiagramBudgetExceeded> { observe(sum, 9) }

        // A cancelled member still has an outer bound far from zero. If
        // skipped, the other member can cover the entire stock.
        val cancelled = shift(10, group("difference", cube(), cube()))
        for (empty in listOf(cube(0), cancelled)) {
            val maybeSkipped = group("minkowski", cube(), empty)
            uncertain(group("difference", cube(), maybeSkipped))
        }
        empty(group("minkowski", cancelled, cancelled))
        uncertain(group("minkowski", *Array(9) { cube() }))
    }

    @Test
    fun cubeContainmentRequiresCertifiedSizesAndAlignment() {
        val range = RealInterval(1.0, 3.0)
        val x = AffineValue.input("x", range)
        val y = AffineValue.input("y", range)
        fun cut(a: Any, b: Any) = group("difference", cube(a), cube(b))
        empty(cut(range, 3))
        empty(cut(listOf(x, 1, 2), listOf(x, 2, 2)))
        empty(cut(2, listOf(2, 2, 2)))
        uncertain(cut(range, range))
        uncertain(cut(x, y))
        uncertain(cut(listOf(x, y, 2), listOf(y, x, 2)))
        empty(group("difference", shift(x, cube()), shift(x, cube(3))))
        empty(group("difference", shift(0, cube()), cube()))
        val flatShift = BoundsNode("translate", listOf("v"), listOf(listOf(x, 0)), listOf(cube()))
        empty(group("difference", flatShift, shift(x, cube())))
        uncertain(group("difference", shift(x, cube()), shift(y, cube())))
        uncertain(group("difference", shift(range, cube()), shift(range, cube())))
        val centered = BoundsNode("cube", listOf("size", "center"), listOf(2, true), emptyList())
        witness(group("difference", centered, cube()))
        empty(group("difference", centered, centered))
        witness(group("difference", cube(), cut(2, 1)))
        // A cutter covering only part of the stock leaves material.
        witness(cut(2, listOf(2, 1, 2)))
    }

    @Test
    fun singletonSumNeedsTheLegacyProfileAndAProvedEmptyOperand() {
        fun legacy(body: BoundsNode) = idealSpatialObservation(listOf(body),
            IdealSpatialContract("nonempty", null), 10000, idealCgal = IdealCgal2021 {})
        val live = shift(7, cube())
        val cancelled = shift(10, group("difference", cube(), cube()))
        val sum = group("minkowski", cancelled, live, cube(0))
        uncertain(sum)
        assertEquals(observe(live), legacy(sum))
        assertEquals("violated", legacy(group("difference", sum, live))["relation"].asString)
        assertEquals("violated", legacy(group("minkowski", cancelled, cube(0)))["relation"].asString)
        val pair = group("minkowski", live, shift(15, cube()))
        assertEquals(observe(pair), legacy(group("minkowski", live, cancelled, shift(15, cube()))))
        val contact = group("intersection", cube(), shift(2, cube()))
        val flat = BoundsNode("scale", listOf("v"), listOf(listOf(0, 1, 1)), listOf(cube()))
        for (other in listOf(contact, flat)) {
            for (body in listOf(group("minkowski", live, other), group("minkowski", other, live))) {
                assertEquals("undetermined", legacy(body)["relation"].asString)
            }
        }
    }

    @Test
    fun backgroundCannotSupplyMaterialOrCutTheForeground() {
        val background = group("background", cube())
        val box = witness(group("union", background, shift(5, cube())))
        assertTrue(box[0].lower > 5)
        witness(group("difference", cube(), background))
        assertFailsWith<UnsupportedOperationException> { observe(group("difference", background, cube())) }
        assertFailsWith<UnsupportedOperationException> { observe(group("intersection", cube(), background)) }
    }

    @Test
    fun textExtrusionCanBeExcludedByHeightAlone() {
        val text = BoundsNode("text", listOf("text"), listOf("X"), emptyList())
        fun letters(height: Any) = BoundsNode("linear_extrude", listOf("height"), listOf(height), listOf(text))
        val mask = letters(RealInterval(.5, 1.0))
        uncertain(mask)
        assertTrue(witness(group("difference", cube(), mask))[2].lower > 1.0)
        uncertain(group("difference", cube(), shift(100, letters(2))))
        uncertain(group("difference", cube(), letters(RealInterval(1.0, 2.0))))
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
        val singular = reflected.copy(values = listOf(listOf(1, 0, 1)))
        uncertain(singular)
        assertTrue(witness(group("difference", cube(), singular))[1].lower > 0)
        witness(group("union", cube(), singular))
        assertFailsWith<UnsupportedOperationException> {
            observe(reflected.copy(values = listOf(listOf(1, RealInterval(-1.0, 1.0), 1))))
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
