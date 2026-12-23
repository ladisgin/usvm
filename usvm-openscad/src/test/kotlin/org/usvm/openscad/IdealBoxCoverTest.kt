package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IdealBoxCoverTest {
    private fun cube(size: Any = 1) = BoundsNode("cube", listOf("size"), listOf(size), emptyList())
    private fun move(x: Any, body: BoundsNode, y: Any = 0, z: Any = 0) =
        BoundsNode("translate", listOf("v"), listOf(listOf(x, y, z)), listOf(body))
    private fun group(op: String, vararg children: BoundsNode) =
        BoundsNode(op, emptyList<String>(), emptyList<Any>(), children.toList())
    private val yz = RealInterval(.2, .8)
    private fun probe(lo: Double, hi: Double) = GeometryBox(listOf(RealInterval(lo, hi), yz, yz))
    private val seam = probe(.75, 1.25)
    private fun check(
        body: BoundsNode, box: GeometryBox = seam, required: BoxRelation = BoxRelation.INSIDE,
        partial: Boolean = false, budget: Int = 4096,
    ) = idealBoxCoverProbe(listOf(body), IntervalGeometryCheck.Probe(box, required, partial), budget)

    @Test
    fun theGapCanBeSmallerThanAnUlpOfEitherFace() {
        // Exact binary64 0.3 + 0.1 lies 2^-55 below binary64 0.4.
        // Both Double addition and adding decimal spellings hide the gap.
        val block = cube(listOf(.1, 1, 1))
        val left = move(.3, block)
        val p = probe(.35, .45)
        assertEquals(false, check(group("union", left, move(.4, block)), p))
        assertEquals(true, check(group("union", left, move(Math.nextDown(.4), block)), p))
        val unknown = group("union", left, move(RealInterval(Math.nextDown(.4), .4), block))
        assertNull(check(unknown, p))
    }

    @Test
    fun everyOctantMattersAtAJunction() {
        val octants = (0..7).map { i -> move(i and 1, cube(), i shr 1 and 1, i shr 2) }
        val box = GeometryBox(List(3) { RealInterval(.9, 1.1) })
        val body = group("union", *octants.reversed().toTypedArray())
        assertEquals(true, check(body, box))
        for (missing in octants.indices) {
            val rest = octants.filterIndexed { i, _ -> i != missing }
            assertEquals(false, check(group("union", *rest.toTypedArray()), box))
        }
        assertNull(check(body, box, budget = 5))
        assertEquals(true, check(body, GeometryBox(List(3) { RealInterval(.9, 2.0) })))
        assertEquals(false, check(body, GeometryBox(List(3) { RealInterval(.9, Math.nextUp(2.0)) })))
    }

    @Test
    fun aVariableCutterMustUseTheOppositeCover() {
        val stock = group("union", cube(), move(1, cube()))
        fun cut(x: Any) = group("difference", stock, move(x, cube()))
        val crossing = cut(RealInterval(.5, 1.5))
        assertNull(check(crossing))
        assertNull(check(crossing, partial = true))
        assertNull(check(crossing, required = BoxRelation.OUTSIDE))
        assertEquals(true, check(cut(RealInterval(1.3, 1.4))))
        val removed = cut(RealInterval(.4, .6))
        assertEquals(false, check(removed))
        assertEquals(true, check(removed, required = BoxRelation.OUTSIDE))
        assertEquals(false, check(removed, partial = true))
        val refill = group("intersection", stock, group("union", cut(.9), move(.9, cube())))
        assertEquals(true, check(refill))
    }

    @Test
    fun absenceOfACommonCoreDoesNotProveSeparation() {
        val moving = move(RealInterval(-1.0, 2.0), cube())
        assertNull(check(moving))
        assertNull(check(moving, partial = true))
        assertNull(check(moving, required = BoxRelation.OUTSIDE))
        val side = group("intersection", cube(), cube(2))
        assertEquals(false, check(side, probe(1.0, 1.25), partial = true))
        assertEquals(true, check(side, probe(1.0, 1.25), required = BoxRelation.OUTSIDE))
        assertEquals(true, check(side, probe(Math.nextDown(1.0), 1.25), partial = true))
        assertEquals(true, check(side, probe(Math.nextUp(1.0), 1.25), required = BoxRelation.OUTSIDE))
    }

    @Test
    fun terminalContactIsForAreaAndVolumeButNeverProfilesOrDegenerateProbes() {
        val face = probe(1.0, 1.0)
        assertNull(check(cube(), face))
        assertNull(check(cube(), face, partial = true))
        val square = cube().copy(operator = "square")
        val area = IntervalGeometryCheck.Probe(GeometryBox(listOf(yz, RealInterval(.5, 1.0))), BoxRelation.INSIDE)
        assertEquals(true, idealBoxCoverProbe(listOf(square), area, 1024))
        val line = GeometryBox(listOf(yz, RealInterval(1.0, 1.0)))
        assertNull(idealBoxCoverProbe(listOf(square), area.copy(box = line), 1024))
        val profile = IdealProfileCovers().union(listOf(square, move(1, square)))
        assertEquals(false, profile(area.box.axes))
        assertEquals(true, profile(listOf(RealInterval(.75, 1.25), yz)))
        assertNull(check(cube(), probe(.25, 1.0), budget = 3))
    }

    @Test
    fun aMovingCenteredBoxRetainsTheExactNestedShiftOnEveryAxis() {
        for (axis in 0..2) {
            fun vector(value: Any, other: Any = 0) = List(3) { if (it == axis) value else other }
            fun shifted(value: Any, part: BoundsNode) =
                BoundsNode("translate", listOf("v"), listOf(vector(value)), listOf(part))
            val length = AffineValue.input("w", RealInterval(.1, 2.0))
            val part = BoundsNode("cube", listOf("size", "center"), listOf(vector(length, 4), true), emptyList())
            // A binary64 sum with 4096 would lose the low bit. The
            // upper contact is now strictly between two input values.
            val body = shifted(4096, shifted(Math.nextUp(.25), shifted(-4096, part)))
            val axes = List(3) { if (it == axis) RealInterval(.5, 1.0) else yz }
            val p = IntervalGeometryCheck.Probe(GeometryBox(axes), BoxRelation.INSIDE)
            val hints = IdealCapHints()
            assertNull(idealBoxCoverProbe(listOf(body), p, 4096, hints))
            val low = Math.nextDown(Math.nextDown(.5))
            assertEquals(IntervalSplitHint("w", Math.nextDown(low), listOf(low, Math.nextDown(1.5))), hints.split)
            val covered = IdealCapHints()
            assertEquals(true, idealBoxCoverProbe(listOf(body, cube(4)), p, 4096, covered))
            assertNull(covered.split)
        }
    }

    @Test
    fun opaqueOrMissingChildrenPreventThisProof() {
        for (bad in listOf(group("union"), group("text"), cube(0), cube(RealInterval(-1.0, 1.0)),
                cube(listOf(1, 2)), group("square"), group("rotate", cube()))) {
            assertNull(check(group("difference", cube(2), bad)))
            assertNull(check(group("intersection", cube(2), bad)))
            assertNull(check(group("union", cube(2), bad)))
        }
    }
}
