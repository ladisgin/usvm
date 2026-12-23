package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import java.math.BigInteger

internal data class FacetSpan(val near: BigDecimal, val far: BigDecimal)
internal data class FacetSector(val u: FacetSpan, val v: FacetSpan, val denominator: BigDecimal)

/** Exact sign of a - b*tan(pi/n) for dyadic inputs with b >= 0. */
internal fun facetSign(a: BigDecimal, b: BigDecimal, n: Int, charge: () -> Unit): Int {
    charge()
    if (b.signum() == 0) return a.signum()
    if (a.signum() <= 0) return -1
    if (n == 4) return a.compareTo(b)
    // Convexity on [0, pi/4] puts tan(pi/n) strictly between 3/n and 4/n.
    val scaled = a * BigDecimal(n)
    if (scaled <= b * BigDecimal(3)) return -1
    if (scaled >= b * BigDecimal(4)) return 1

    // cos(2*atan(a/b)) = (b^2-a^2)/(b^2+a^2) decreases as a/b grows.
    // Compare it with cos(2*pi/n), the largest root of T_(n/4).
    val lattice = BigDecimal(BigInteger.ONE.shiftLeft(maxOf(0, a.scale(), b.scale())))
    val x = (a * lattice).toBigIntegerExact()
    val y = (b * lattice).toBigIntegerExact()
    // Bound the size of integer powers after deeply nested inverse scales.
    if (maxOf(x.bitLength(), y.bitLength()) > 1024) throw ArithmeticException("Facet precision limit")
    val aa = x * x
    val bb = y * y
    return -compareToLargestRoot(bb - aa, bb + aa, n / 4, charge)
}

/** At an axial vertex of a regular n-gon the two incident facets bound
 * the sector by |u| + |v|*tan(pi/n) <= r. Both absolute coordinates are
 * monotone in this test. The frame puts them over a common denominator. */
internal class IdealFacetMotion(
    private val n: Int, private val size: RealInterval, diameter: Boolean, private val motion: RoundedMotion?,
    private val bottom: RealInterval, private val top: RealInterval, private val charge: () -> Unit,
) {
    private val factor = if (diameter) BigDecimal("0.5") else BigDecimal.ONE

    fun classify(frame: IdealPrismFrame, localZ: RealInterval, open: Boolean): BoxRelation {
        val axial = slab(localZ, bottom, top, 0.0)
        if (axial == BoxRelation.OUTSIDE) return axial
        val (u, v, denominator) = frame.facetSector(n) ?: return BoxRelation.UNKNOWN
        val weight = denominator * factor
        fun near(value: Double) = facetSign(BigDecimal(value) * weight - u.near, v.near, n, charge)
        fun far(value: Double) = facetSign(BigDecimal(value) * weight - u.far, v.far, n, charge)
        val first = motion?.let { it.at(it.input.domain.lower) } ?: size.lower
        val last = motion?.let { it.at(it.input.domain.upper) } ?: size.upper
        // Equality suffices only for the open interior of a full-dimensional
        // probe. A point used as a witness needs strict radial clearance.
        val closest = near(maxOf(first, last))
        if (closest < 0 || open && closest == 0) return BoxRelation.OUTSIDE
        val furthest = far(minOf(first, last))
        if (axial == BoxRelation.INSIDE && (furthest > 0 || open && furthest == 0)) return BoxRelation.INSIDE
        if (motion != null && open) frame.suggestSplit {
            monotoneSignHint(motion.input, listOf({ near(motion.at(it)) }, { far(motion.at(it)) }))
        }
        return BoxRelation.UNKNOWN
    }
}
