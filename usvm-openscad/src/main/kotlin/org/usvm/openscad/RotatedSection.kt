package org.usvm.openscad

import org.usvm.approximation.RealInterval

private fun point(x: Double) = RealInterval(x, x)

/**
 * Classify an XY box relative to the centre of a rotating regular polygon.
 * The vertex on +X at zero rotation fixes the phase. The caller checks Z.
 * Both results require strict clearance, including at the ends of the arc.
 */
internal fun classifyRotatedSection(
    p: VolumeAxes, radius: RealInterval, n: Int, degrees: RealInterval, charge: () -> Unit,
): BoxRelation {
    if (p.size < 2 || n !in 3..256 || radius.lower < .001) return BoxRelation.UNKNOWN
    val halfStep = point(180.0) / point(n.toDouble())
    val apothem = radius * halfStep.cosDegrees()
    val x = p[0]
    val y = p[1]
    var contained = true
    for (i in 0 until n) {
        charge()
        val angle = degrees + halfStep * point(2.0 * i + 1)
        val cosine = angle.cosDegrees()
        val sine = angle.sinDegrees()
        val coarse = x * cosine + y * sine
        if (coarse.lower > apothem.upper) return BoxRelation.OUTSIDE
        if (coarse.upper < apothem.lower) continue

        // For any fixed point f(t) = x cos(t) + y sin(t). Where f is
        // positive it is concave, so the minimum is at an endpoint.
        fun at(t: Double) = x * point(t).cosDegrees() + y * point(t).sinDegrees()
        val start = at(angle.lower)
        val end = at(angle.upper)
        if (coarse.lower > 0.0 && minOf(start.lower, end.lower) > apothem.upper) {
            return BoxRelation.OUTSIDE
        }
        if (!contained) continue

        // At each angle the support of a box is attained at a corner.
        // A corner with derivative of fixed sign needs only the endpoints.
        // Otherwise an interior maximum can reach the distance to the centre.
        contained = maxOf(start.upper, end.upper) < apothem.lower &&
            doubleArrayOf(x.lower, x.upper).all { a ->
                doubleArrayOf(y.lower, y.upper).all { b ->
                    val u = point(a)
                    val v = point(b)
                    val derivative = v * cosine - u * sine
                    derivative.lower >= 0 || derivative.upper <= 0 ||
                        (u * u + v * v).upper < (apothem * apothem).lower
                }
            }
    }
    return if (contained) BoxRelation.INSIDE else BoxRelation.UNKNOWN
}
