package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RotatedSectionTest {
    private fun fixed(x: Double) = RealInterval(x, x)

    private fun pin(box: VolumeAxes, angle: RealInterval, radius: RealInterval = fixed(4.0)) =
        classifyRotatedSection(box, radius, 50, angle) {}

    @Test
    fun pivotEntersTheFormerlyClearProbeAndItsReflection() {
        val p = listOf(RealInterval(3.987, 3.989), RealInterval(.25, .252))
        assertEquals(BoxRelation.OUTSIDE, pin(p, fixed(0.0)))
        assertEquals(BoxRelation.INSIDE, pin(p, RealInterval(3.5, 3.7)))
        assertEquals(BoxRelation.UNKNOWN, pin(p, RealInterval(0.0, 7.2)))
        val q = listOf(RealInterval(3.9942, 3.9946), RealInterval(.13928, .13970))
        val angle = RealInterval(1.8, 2.2)
        assertEquals(BoxRelation.INSIDE, pin(q, angle))
        assertEquals(BoxRelation.INSIDE, pin(listOf(q[0], -q[1]), -angle))
        assertEquals(BoxRelation.OUTSIDE, pin(q, -angle))
    }

    @Test
    fun aNarrowProbeDistinguishesTheTwoHoleDiameters() {
        val p = listOf(RealInterval(3.99188, 3.99193), RealInterval(.25112, .25118))
        assertEquals(BoxRelation.INSIDE, pin(p, fixed(3.6)))
        assertEquals(BoxRelation.INSIDE, pin(p, RealInterval(3.58, 3.62)))
        assertEquals(BoxRelation.OUTSIDE, pin(p, fixed(0.0), fixed(4.0075)))
        assertEquals(BoxRelation.INSIDE, pin(p, fixed(0.0), fixed(4.008)))
        assertEquals(BoxRelation.UNKNOWN, pin(p, fixed(0.0), RealInterval(4.0075, 4.008)))
    }

    @Test
    fun theTwoProjectedCoordinatesShareOneAngle() {
        fun square(p: VolumeAxes, angle: RealInterval) = classifyRotatedSection(p, fixed(1.0), 4, angle) {}
        // At 5 to 20 degrees the interval sum of the separate projections
        // exceeds the apothem, but the projection itself increases throughout.
        val inside = List(2) { RealInterval(.53, .532) }
        assertEquals(BoxRelation.INSIDE, square(inside, RealInterval(-40.0, -25.0)))
        // The whole arc from 15 to 75 degrees separates this box. The
        // minimum is at one of the endpoints, the maximum between them.
        val outside = List(2) { RealInterval(.6, .61) }
        assertEquals(BoxRelation.OUTSIDE, square(outside, RealInterval(-30.0, 30.0)))
        // A full turn can cover a small box even though every derivative changes sign.
        assertEquals(BoxRelation.INSIDE, square(listOf(fixed(.5), fixed(.4)), RealInterval(0.0, 360.0)))
    }

    @Test
    fun endpointsAloneDoNotProveContainmentAndContactIsNotStrict() {
        fun square(x: Double, angle: RealInterval) =
            classifyRotatedSection(listOf(fixed(x), fixed(0.0)), fixed(1.0), 4, angle) {}
        assertEquals(BoxRelation.INSIDE, square(.75, fixed(-90.0)))
        assertEquals(BoxRelation.INSIDE, square(.75, fixed(0.0)))
        assertEquals(BoxRelation.OUTSIDE, square(.75, fixed(-45.0)))
        assertEquals(BoxRelation.UNKNOWN, square(.75, RealInterval(-90.0, 0.0)))
        assertEquals(BoxRelation.UNKNOWN, square(1.0, fixed(0.0)))
    }

    @Test
    fun requireKnownFacetsAndChargeEveryOne() {
        val p = listOf(fixed(0.0), fixed(0.0))
        var charges = 0
        fun check(n: Int, radius: Double) = classifyRotatedSection(p, fixed(radius), n, fixed(1.0)) { charges++ }
        for (n in listOf(0, 2, 257)) assertEquals(BoxRelation.UNKNOWN, check(n, 1.0))
        assertEquals(BoxRelation.UNKNOWN, check(50, .0001))
        assertEquals(0, charges)
        assertEquals(BoxRelation.INSIDE, check(50, 4.0))
        assertEquals(50, charges)
        assertFailsWith<IllegalStateException> {
            classifyRotatedSection(p, fixed(4.0), 50, fixed(1.0)) { error("budget") }
        }
    }
}
