package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IdealDiagonalTest {
    private fun node(op: String, vararg args: Pair<String, Any>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(op, args.map { it.first }, args.map { it.second }, children)

    private fun radius(lo: Double = 2.4, hi: Double = 4.5) = AffineValue.input("radius", RealInterval(lo, hi))
    private fun sphere(r: AffineValue, n: Int) = node("sphere", "r" to r, "\$fn" to n)
    private fun cylinder(r: AffineValue, n: Int = 8) =
        node("cylinder", "h" to 3, "center" to true, "r" to r, "\$fn" to n)

    private fun sum(shift: List<*>, kernel: BoundsNode): BoundsNode {
        val stock = node("translate", "v" to shift, children = listOf(node("cube", "size" to 8)))
        return node("minkowski", children = listOf(stock, kernel))
    }

    private val radial = RealInterval(1.0, 1.125)
    private val middle = RealInterval(2.0, 3.0)
    private fun probe(free: Int = 2) = IntervalGeometryCheck.Probe(
        GeometryBox(List(3) { if (it == free) middle else radial }), BoxRelation.INSIDE)

    private fun check(
        body: BoundsNode, query: IntervalGeometryCheck.Probe = probe(), cut: Double? = null,
    ): Boolean? {
        val hints = mutableListOf<IntervalSplitHint>()
        val result = idealVolumeProbe(listOf(body), query, 100000, emptyMap(), false, onSplit = { hints.add(it) })
        assertEquals(listOfNotNull(cut?.let { IntervalSplitHint("radius", it) }), hints)
        return result
    }

    // The cuts are the lower binary64 neighbours of t / (1 - k / sqrt(2))
    // at t=1 and 9/8. For spheres k=cos(pi/n), computed by half-angle
    // square roots at 256-bit precision. For cylinders k=1.
    private fun transitions(free: Int, full: Double, overlap: Double, kernel: (AffineValue) -> BoundsNode) {
        fun shape(r: AffineValue): BoundsNode = sum(List(3) { if (it == free) 0 else r }, kernel(r))
        val p = probe(free)
        fun verify(q: IntervalGeometryCheck.Probe, cut: Double, left: Boolean) {
            assertNull(check(shape(radius()), q, cut))
            assertEquals(left, check(shape(radius(hi = cut)), q))
            assertEquals(!left, check(shape(radius(lo = Math.nextUp(cut))), q))
        }
        verify(p, full, true)
        verify(p.copy(partialOverlap = true), overlap, true)
        verify(p.copy(required = BoxRelation.OUTSIDE), overlap, false)
    }

    @Test
    fun sphericalCutsInAllThreePlanes() {
        transitions(0, 2.8841839975325905, 3.2447069972241644) { sphere(it, 8) }
        // At r=2.4, t=1 the corner is inside, but T6(4*((r-t)/r)^2-1)
        // is positive. Testing just the final sign picks a different root.
        transitions(1, 3.3451236078507334, 3.763264058832075) { sphere(it, 24) }
        transitions(2, 3.4135930194946713, 3.8402921469315054) { sphere(it, 256) }
    }

    @Test
    fun cylinderCutsFollowTheRotatedAxis() {
        transitions(2, 3.414213562373095, 3.840990257669732) { cylinder(it) }
        transitions(0, 3.414213562373095, 3.840990257669732) {
            node("rotate", "a" to listOf(0, 90, 0), children = listOf(cylinder(it, 40)))
        }
        // Keep the stock in XY while turning the cylinder. Its axial
        // cap at X=r-1.5 crosses the probe although the XY test passes.
        val r = radius(hi = 3.3)
        val turned = node("rotate", "a" to listOf(0, 90, 0), children = listOf(cylinder(r)))
        assertNull(check(sum(listOf(r, r, 0), turned)))
    }

    @Test
    fun rotatedStockRetainsItsActualLowerFaces() {
        // Rotation moves both lower faces from 0 to -8. The last
        // translation is still by r, so the far corner at -7 has t=1.
        fun body(r: AffineValue): BoundsNode {
            val rotated = node("rotate", "a" to 180, children = listOf(node("cube", "size" to 8)))
            val block = node("translate", "v" to listOf(r, r, 0), children = listOf(rotated))
            return node("minkowski", children = listOf(cylinder(r), block))
        }
        val side = RealInterval(-7.0, -6.875)
        val p = probe().copy(box = GeometryBox(listOf(side, side, middle)))
        val cut = 3.414213562373095
        assertNull(check(body(radius()), p, cut))
        assertEquals(true, check(body(radius(hi = cut)), p))
        assertEquals(false, check(body(radius(lo = Math.nextUp(cut))), p))
    }

    @Test
    fun bothTranslationsAndTheKernelNeedTheSameInput() {
        val r = radius(hi = 3.3)
        val u = AffineValue.input("other", r.bounds)
        assertEquals(true, check(sum(listOf(r, r, 0), cylinder(r))))
        // The corner is inside at both shifts equal to 2.4. With radius
        // 2.4 even one shift of 3.3 puts it outside the circumscribed disk.
        for (shift in listOf(listOf(u, r, 0), listOf(r, u, 0), listOf(u, u, 0))) {
            assertNull(check(sum(shift, cylinder(r))))
        }
    }

    @Test
    fun useTheCommonRangeWhenTheShiftWasNarrowedAfterTheKernel() {
        // Earlier and later uses of one input can carry different path
        // bounds. At r=2.4 the corner is inside, at r=4.5 it is outside.
        // Squaring .25 - 1 at the unconstrained lower bound loses its sign.
        val r = radius(lo = .25)
        val shift = r.copy(bounds = RealInterval(2.4, 4.5))
        for ((kernel, full, overlap) in listOf(
            Triple(cylinder(r), 3.414213562373095, 3.840990257669732),
            Triple(sphere(r, 24), 3.3451236078507334, 3.763264058832075),
        )) {
            val rounded = sum(listOf(shift, shift, 0), kernel)
            assertNull(check(rounded, cut = full))
            assertNull(check(rounded, probe().copy(partialOverlap = true), overlap))
            assertNull(check(rounded, probe().copy(required = BoxRelation.OUTSIDE), overlap))
            val inside = shift.copy(bounds = RealInterval(2.4, 3.0))
            assertEquals(true, check(sum(listOf(inside, shift, 0), kernel)))
            val outside = shift.copy(bounds = RealInterval(4.0, 4.5))
            assertEquals(false, check(sum(listOf(shift, outside, 0), kernel)))
        }
    }

    @Test
    fun theDiagonalFormulaDoesNotApplyToEveryCorner() {
        val r = radius(hi = 3.3)
        val shift = listOf(r, r, 0)
        // A dodecagon meets the diagonal at an edge instead of a vertex.
        assertNull(check(sum(shift, cylinder(r, 12))))
        val offAxis = GeometryBox(listOf(radial, RealInterval(.8, .875), middle))
        assertNull(check(sum(shift, cylinder(r)), probe().copy(box = offAxis)))
        // The extra distance above the stock matters for a sphere even
        // though its horizontal projection always covers the probe.
        val high = GeometryBox(listOf(radial, radial, RealInterval(9.125, 9.25)))
        assertNull(check(sum(shift, sphere(r, 24)), probe().copy(box = high)))
    }

    @Test
    fun anotherLimitingOperandCanRemoveAllTheMaterial() {
        val r = radius()
        val rounded = sum(listOf(r, r, 0), cylinder(r))
        val width = AffineValue.input("width", RealInterval(.5, 2.0))
        val mask = node("cube", "size" to listOf(width, 8, 8))
        // Both operands vary across their transitions. Neither alone can
        // certify the result or select a single limiting face.
        val body = node("intersection", children = listOf(mask, rounded))
        assertNull(check(body))
        assertNull(check(body, probe().copy(partialOverlap = true)))
        assertNull(check(body, probe().copy(required = BoxRelation.OUTSIDE)))
    }
}
