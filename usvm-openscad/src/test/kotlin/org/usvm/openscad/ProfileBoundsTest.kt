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
        assertNull(revolve(offset(0, robust)))
        assertNull(revolve(shape("intersection", children = listOf(robust, square(4, 12)))))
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
