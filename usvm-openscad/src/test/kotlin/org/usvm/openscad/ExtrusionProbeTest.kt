package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExtrusionProbeTest {
    private val x = AffineValue.input("x", RealInterval(1.0, 2.0))
    private val origin = RealInterval(-0.25, 0.25)
    private fun box(lo: Double, hi: Double) = GeometryBox(listOf(origin, origin, RealInterval(lo, hi)))

    private fun node(name: String, vararg args: Pair<String?, Any?>, child: BoundsNode? = null) =
        BoundsNode(name, args.map { it.first }, args.map { it.second }, listOfNotNull(child))

    private val square = node("square")
    private fun extrusion(vararg args: Pair<String?, Any?>, profile: BoundsNode = square) =
        node("linear_extrude", *args, child = profile)

    @Test
    fun variableProfilesNeedNoXYApproximationWhenZSeparates() {
        val profiles = listOf(
            node("square", null to listOf(x, 2), "center" to true),
            node("circle", "r" to x, "\$fn" to 12),
            node("polygon", null to listOf(listOf(0, 0), listOf(x, 0), listOf(0, 1))),
            node("text", null to "a", "size" to x),
            node("offset", "delta" to x, child = square),
            node("projection", child = node("cube", null to x)),
        )
        for (profile in profiles) {
            val solid = extrusion(null to 1, "\$fn" to 0, "\$fa" to 12, "\$fs" to 2, profile = profile)
            assertTrue(outsideExtrusion(solid, box(20.0, 21.0)), profile.operator)
            assertTrue(outsideExtrusion(solid, box(-2.0, -1.0)), profile.operator)
            assertFalse(outsideExtrusion(solid, box(0.5, 0.6)), profile.operator)
            assertFalse(outsideExtrusion(solid, box(1.0, 2.0)), profile.operator)
        }
    }

    @Test
    fun twistScaleAndSlicesPreserveTheWholeHeightInterval() {
        val solid = extrusion("height" to x, "twist" to x, "slices" to 5, "scale" to listOf(2, x))
        assertTrue(outsideExtrusion(solid, box(2.1, 3.0)))
        assertTrue(outsideExtrusion(solid, box(-0.3, -0.1)))
        assertFalse(outsideExtrusion(solid, box(1.5, 1.6)))
        assertFalse(outsideExtrusion(solid, box(2.001, 3.0)))
        assertFalse(outsideExtrusion(solid, box(-1.0, -0.001)))
        assertFalse(outsideExtrusion(solid, box(-1.0, 3.0)))
        assertTrue(outsideExtrusion(extrusion("height" to 1, "twist" to x), box(20.0, 21.0)))
        assertTrue(outsideExtrusion(extrusion("height" to x, "scale" to 2, "slices" to 5), box(20.0, 21.0)))
    }

    @Test
    fun centeredCapsAndDefaultHeight() {
        val solid = extrusion("height" to x, "center" to true)
        assertTrue(outsideExtrusion(solid, box(-2.0, -1.1)))
        assertTrue(outsideExtrusion(solid, box(1.1, 2.0)))
        assertFalse(outsideExtrusion(solid, box(-1.0, -0.9)))
        assertFalse(outsideExtrusion(solid, box(1.0, 1.1)))
        assertFalse(outsideExtrusion(extrusion(), box(20.0, 21.0)))
        assertTrue(outsideExtrusion(extrusion(), box(101.0, 102.0)))
    }

    @Test
    fun invalidParametersAndNonVerticalAxesPreventProof() {
        val remote = box(300.0, 301.0)
        for (option in listOf("v" to listOf(1, 0, 5), "file" to "part.dxf", "center" to 1,
                "height" to 1, "scale" to 0, "scale" to listOf(-1, 2), "slices" to 2.5,
                "slices" to x, "twist" to Double.NaN, "convexity" to -1, "\$fs" to 0, "\$fn" to 2)) {
            assertFalse(outsideExtrusion(extrusion("height" to 1, option), remote), option.toString())
        }
        for (h in listOf(0, -1, 0.001, 1e30, Double.POSITIVE_INFINITY, RealInterval(-1.0, 2.0))) {
            assertFalse(outsideExtrusion(extrusion("height" to h), remote))
        }
        assertFalse(outsideExtrusion(extrusion("height" to x), remote.copy(translationMagnitude = 4095.0)))
        assertFalse(outsideExtrusion(node("linear_extrude", "height" to 1), remote))
        assertFalse(outsideExtrusion(node("rotate_extrude", child = square), remote))
        assertFalse(outsideExtrusion(extrusion(null to 1, null to 2), remote))
    }

    @Test
    fun invalidOrUnverifiedProfileIsNotHiddenByTheHeightGuard() {
        val profiles = listOf(
            node("square", "size" to RealInterval(-1.0, 2.0)),
            node("circle", "r" to x, "d" to x),
            node("polygon", null to listOf(listOf(0, 0), listOf(x, 0), listOf(0, 0))),
            node("polygon", null to listOf(listOf(0, 0), listOf(1, 1), listOf(1, 0), listOf(0, 1))),
            node("text", null to "", "size" to x),
            node("offset", "delta" to x, child = node("square", null to 0)),
            node("projection", "cut" to true, child = node("cube")),
            node("import", "file" to "missing.dxf"),
            node("cube"),
        )
        for (profile in profiles) {
            assertFalse(outsideExtrusion(extrusion("height" to 1, profile = profile), box(20.0, 21.0)), profile.operator)
        }
    }
}
