package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileBoundsTest {
    private fun shape(name: String, vararg args: Pair<String, Any?>, children: List<BoundsNode> = emptyList()) =
        BoundsNode(name, args.map { it.first }, args.map { it.second }, children)

    private fun square(width: Number, height: Number) = shape("square", "size" to listOf(width, height))

    private fun revolve(profile: BoundsNode) =
        symbolicZBounds(listOf(shape("rotate_extrude", "\$fn" to 32, children = listOf(profile))))

    private fun offset(radius: Any?, profile: BoundsNode) = shape("offset", "r" to radius, children = listOf(profile))

    private fun taper(bottom: Any, top: Any, height: Double = 12.0) =
        listOf(listOf(0, 0), listOf(0, height), listOf(top, height), listOf(bottom, 0))

    private fun polygon(points: List<List<Any>>) = shape("polygon", "points" to points)

    @Test
    fun orderedTaperRetainsAxialExtremaOverTheWholeRadiusInterval() {
        val radius = AffineValue.input("top", RealInterval(4.0, 6.0))
        val points = taper(3, radius)
        val reversed = points.reversed()
        for (order in listOf(points, reversed.drop(1) + reversed.take(1))) {
            val (low, high) = assertNotNull(revolve(polygon(order)))
            assertTrue(low.lower >= -0.001 && low.upper <= 0.001)
            assertTrue(high.lower >= 11.999 && high.upper <= 12.001)
        }
    }

    @Test
    fun taperProofRejectsCollapsedCrossedOrUnorderedProfiles() {
        val radius = AffineValue.input("top", RealInterval(0.0, 6.0))
        assertNull(revolve(polygon(taper(3, radius))))
        assertNull(revolve(polygon(taper(-3, 5))))
        assertNull(revolve(polygon(taper(3, 5, height = 0.0))))
        val points = taper(3, 5)
        assertNull(revolve(polygon(listOf(points[0], points[2], points[1], points[3]))))
    }

    @Test
    fun taperProofDeclinesContoursThatCleanupCanRemoveOrAlter() {
        val thin = polygon(taper(3, 5, height = 1.0 / 65536))
        val acute = polygon(taper(1.0 / 256, 128, height = 0.25))
        val robust = polygon(taper(3, 5))
        assertNull(revolve(thin))
        assertNull(revolve(acute))
        assertNull(revolve(shape("scale", "v" to listOf(1, 256), children = listOf(thin))))
        assertNotNull(revolve(offset(0, robust)))
        assertNull(revolve(shape("intersection", children = listOf(robust, square(4, 12)))))
    }

    @Test
    fun interiorWindowCutsTheEnlargedTaperAtExactAxialLevels() {
        val top = AffineValue.input("top", RealInterval(4.0, 6.0))
        val p = polygon(taper(3, top))
        fun shift(dx: Double, n: BoundsNode) = shape("translate", "v" to listOf(dx, 0), children = listOf(n))
        val scaled = shape("scale", "v" to 10, children = listOf(shift(-3.0, p)))
        val enlarged = offset(0, offset(0, shift(3.0, scaled)))
        val cut = shape("difference", children = listOf(enlarged, square(100, 0)))
        val window = square(2, 12)
        for (operands in listOf(listOf(cut, window), listOf(window, cut))) {
            val (low, high) = assertNotNull(revolve(shape("intersection", children = operands)))
            assertTrue(low.lower >= -0.001 && low.upper <= 0.001)
            assertTrue(high.lower >= 11.999 && high.upper <= 12.001)
        }
        assertNull(revolve(enlarged))
        assertNull(revolve(shape("intersection", children = listOf(cut, square(3, 12)))))
        val nonemptyCut = shape("difference", children = listOf(enlarged, square(1, 3)))
        assertNull(revolve(shape("intersection", children = listOf(window, nonemptyCut))))
        assertNull(revolve(offset(0.25, p)))
        assertNull(revolve(shift(0.000001, p)))
    }

    @Test
    fun cornerEnlargementsRetainBothCapsOnlyWithTheRequiredMasksAndMatchingCoordinates() {
        val r = AffineValue.input("rim", RealInterval(4.0, 6.0))
        val other = AffineValue.input("other", r.bounds)
        val source = polygon(taper(3, r))
        fun translate(x: Any, y: Double, child: BoundsNode) =
            shape("translate", "v" to listOf(x, y), children = listOf(child))
        fun enlargement(radius: Any, minusRadius: Any, level: Double, child: BoundsNode): BoundsNode {
            val scaled = shape("scale", "v" to 10, children = listOf(translate(minusRadius, -level, child)))
            return offset(0, offset(0, translate(radius, level, scaled)))
        }
        val base = enlargement(3, -3, 0.0, source)
        val rim = enlargement(r, r.negated(), 12.0, source)
        val notch = translate(-0.01, -0.01, square(7, 0.01))
        fun clipped(upper: BoundsNode = rim, upperMask: BoundsNode = notch, lowerMask: BoundsNode = square(7, 0),
                    limit: BoundsNode = source): Pair<RealInterval, RealInterval>? {
            val a = shape("difference", children = listOf(upper, upperMask))
            val b = shape("difference", children = listOf(base, lowerMask))
            val joined = shape("union", children = listOf(a, b))
            val trimmed = shape("intersection", children = listOf(limit, joined))
            return revolve(shape("hull", children = listOf(trimmed)))
        }
        val (low, high) = assertNotNull(clipped())
        assertTrue(low.lower >= -0.001 && low.upper <= 0.001)
        assertTrue(high.lower >= 11.999 && high.upper <= 12.001)
        assertNull(clipped(upper = enlargement(other, other.negated(), 12.0, source)))
        assertNull(clipped(upper = enlargement(r, other.negated(), 12.0, source)))
        assertNull(clipped(limit = polygon(taper(3, other))))
        assertNull(clipped(upper = offset(1, offset(-1, rim))))
        assertNull(clipped(lowerMask = square(7, 12)))
        assertNull(clipped(upperMask = translate(-0.01, -0.009, square(7, 0.01))))
        assertNull(clipped(upperMask = translate(-0.01, -0.01, square(2, 0.01))))

        // The upper branch opens around the top corner; the lower one has a
        // separate mirrored notch. Upper-edge dominance may fail by a grid
        // cell on this family even though the axis remains protected.
        fun opening(radius: Double, inner: Double = -radius, facets: Int = 32) =
            shape("offset", "r" to radius, "\$fn" to facets, children = listOf(offset(inner, rim)))
        fun topNotch(width: Double, upperLip: Double = 0.01, x: Double = -0.01) = translate(x, 12 + upperLip,
            shape("mirror", "v" to listOf(0, 1), children = listOf(square(width, 1))))
        val (roundLow, roundHigh) = assertNotNull(clipped(upper = opening(1.0), lowerMask = topNotch(7.0)))
        assertTrue(roundLow.lower >= -0.001 && roundLow.upper <= 0.001)
        assertTrue(roundHigh.lower >= 11.999 && roundHigh.upper <= 12.001)
        assertNull(clipped(upper = opening(1.0, inner = -2.0), lowerMask = topNotch(7.0)))
        assertNull(clipped(upper = opening(1.0, facets = 128), lowerMask = topNotch(7.0)))
        assertNull(clipped(upper = opening(1.0), lowerMask = topNotch(5.0)))
        assertNull(clipped(upper = opening(1.0), lowerMask = topNotch(7.0, 1.0 / 65536)))
        assertNull(clipped(upper = opening(1.0), lowerMask = topNotch(7.0, 65.0 / 65536, -1.0 / 32)))
    }

    @Test
    fun enlargingAZeroOffsetCannotRecoverAnErasedContour() {
        val thin = 1.0 / 65536
        val r = AffineValue.input("r", RealInterval(4.0, 6.0))
        val rect = shape("square", "size" to listOf(r, 12))
        val trapezoid = polygon(taper(3, r))
        for ((size, scale) in listOf(listOf(2.0, thin) to listOf(1, 256),
                                      listOf(thin, 2.0) to listOf(256, 1))) {
            val mask = shape("scale", "v" to scale,
                children = listOf(offset(0, shape("square", "size" to size))))
            assertNull(revolve(shape("intersection", children = listOf(trapezoid, mask))))
            assertNull(revolve(shape("intersection", children = listOf(rect, mask))))
        }
        val clippedWindow = shape("union", children = listOf(square(2, 12)))
        assertNotNull(revolve(shape("intersection", children = listOf(trapezoid, clippedWindow))))
    }

    @Test
    fun magnificationRequiresTheContourToSurviveEarlierClipping() {
        val thin = 1.0 / 65536
        val strip = square(2, thin)
        val clip = shape("translate", "v" to listOf(5, 0), children = listOf(square(1, 1)))
        val radius = AffineValue.input("r", RealInterval(4.0, 6.0))
        val outer = shape("square", "size" to listOf(radius, 12))
        val masks = listOf(polygon(taper(2, 2, height = thin)),
            shape("intersection", children = listOf(strip, square(2, 1))),
            shape("difference", children = listOf(strip, clip)))
        fun enlarged(mask: BoundsNode) = shape("scale", "v" to listOf(1, 256), children = listOf(mask))
        for (mask in masks) {
            assertNull(revolve(shape("intersection", children = listOf(outer, enlarged(mask)))))
        }
        val (low, high) = assertNotNull(revolve(enlarged(square(2, 1))))
        assertTrue(low.upper <= 0.001 && high.lower >= 255.999)
    }

    @Test
    fun taperProofRequiresBoundedFixedTessellation() {
        val top = AffineValue.input("top", RealInterval(500.0, 501.0))
        val profile = polygon(taper(0.001, top, height = 500.0))
        val rotation = shape("rotate_extrude", "\$fn" to 0, "\$fa" to 0.05, "\$fs" to 0.01,
            children = listOf(profile))
        assertNull(symbolicZBounds(listOf(rotation)))
        assertNotNull(revolve(profile))
    }

    @Test
    fun differenceClipsAnEntireHorizontalSlab() {
        val clip = shape("translate", "v" to listOf(-1, -10), children = listOf(square(8, 21)))
        val profile = shape("difference", children = listOf(square(5, 12), clip))
        val (low, high) = assertNotNull(revolve(profile))
        assertTrue(low.lower >= 10.999 && low.upper <= 11.001)
        assertTrue(high.lower >= 11.999 && high.upper <= 12.001)
    }

    @Test
    fun openingRetainsTheAxialExtremaForEveryCorrelatedRadius() {
        val radius = AffineValue.input("r", RealInterval(0.25, 2.0))
        val rounded = offset(radius, offset(radius.negated(), square(16, 12)))
        val clipped = shape("intersection", children = listOf(rounded, square(16, 12)))
        val shifted = shape("translate", "v" to listOf(1, 0), children = listOf(clipped))
        val (low, high) = assertNotNull(revolve(shifted))
        assertTrue(low.lower >= -0.001 && low.upper <= 0.001)
        assertTrue(high.lower >= 11.999 && high.upper <= 12.001)
    }

    @Test
    fun equalDomainsDoNotProveThatOffsetsCancel() {
        val radius = AffineValue.input("r", RealInterval(0.25, 2.0))
        val unrelated = AffineValue.input("s", radius.bounds)
        assertNull(revolve(offset(radius, offset(unrelated.negated(), square(16, 12)))))
        assertNull(revolve(offset(8, offset(-8, square(16, 12)))))
    }

    @Test
    fun invalidNativeFragmentAndTransformParametersCannotReceiveAProof() {
        val rectangle = square(2, 3)
        for (name in listOf("\$fa", "\$fs")) {
            assertNull(symbolicZBounds(listOf(shape("rotate_extrude", name to 0.0001, "\$fn" to 32,
                children = listOf(rectangle)))))
            val cut = shape("offset", name to 0.0001, "r" to -0.5, children = listOf(rectangle))
            assertNull(revolve(offset(0.5, cut)))
        }
        assertNull(symbolicZBounds(listOf(shape("rotate_extrude", "\$fn" to 2, children = listOf(rectangle)))))
        assertNull(symbolicZBounds(listOf(BoundsNode("rotate_extrude", listOf(null), listOf(360), listOf(rectangle)))))
        assertNull(revolve(shape("mirror", "v" to listOf(0, 1e-300), children = listOf(rectangle))))
    }

    @Test
    fun solidsTouchingOnlyOnARingCannotReceiveABoundsProof() {
        val second = shape("translate", "v" to listOf(1, 1), children = listOf(square(1, 1)))
        assertNull(revolve(shape("union", children = listOf(square(1, 1), second))))
    }

    @Test
    fun emptyCrossAxisAndUnresolvedSliverCannotBeCertified() {
        val rectangle = square(5, 8)
        assertNull(revolve(shape("difference", children = listOf(rectangle, rectangle))))
        assertNull(revolve(shape("translate", "v" to listOf(-2, 0), children = listOf(rectangle))))
        assertNull(revolve(square(2, 1e-6)))
        val bowtie = listOf(listOf(0, 0), listOf(1, 1), listOf(0, 1), listOf(1, 0))
        assertNull(revolve(shape("polygon", "points" to bowtie)))
    }
}
