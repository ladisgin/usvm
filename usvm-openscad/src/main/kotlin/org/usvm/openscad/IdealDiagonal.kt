package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import java.math.BigInteger

/** On two axes the displacement of the selected corner is r-t, with
 * 0 < t < r. Convexity and reflection symmetry make membership monotone
 * in both absolute coordinates. A strictly interior nearest corner gives
 * positive overlap, a strictly exterior farthest corner refutes coverage.
 * On the other side of either threshold the whole probe is classified. */
internal fun diagonalContact(
    t: BigDecimal, radius: RealInterval, input: RealInput, n: Int, sphere: Boolean,
    required: BoxRelation, hints: IdealCapHints, charge: () -> Unit,
): Boolean? {
    // Squaring preserves the order of distances only on this branch.
    if (t.signum() <= 0 || t >= BigDecimal(radius.lower)) return null

    // Negative inside, positive outside. Put the exact dyadic coordinates
    // on a common integer lattice before taking any differences or powers.
    fun side(value: Double): Int {
        charge()
        val r = BigDecimal(value)
        val scale = BigDecimal(BigInteger.ONE.shiftLeft(maxOf(r.scale(), t.scale())))
        val rr = (r * scale).toBigIntegerExact().pow(2)
        val dd = ((r - t) * scale).toBigIntegerExact().pow(2)
        // A regular n-gon has a diagonal vertex when n is divisible by 8.
        if (!sphere) return dd.shiftLeft(1).compareTo(rr)
        // On a meridian the diagonal bisects two latitude rings. In
        // the equatorial plane it hits the middle of a vertical edge.
        // Both chords reach r*cos(pi/n), so compare 4((r-t)/r)^2 - 1
        // with cos(2*pi/n), the largest zero of T_(n/4).
        return compareToLargestRoot(dd.shiftLeft(2) - rr, rr, n / 4, charge)
    }

    // (r-t)/r increases with positive r. Only strict endpoint proofs
    // decide a box. Searching the ordered positive bits gives a hint,
    // never a decision for either of the two resulting children.
    val first = side(radius.lower)
    if (first > 0) return required == BoxRelation.OUTSIDE
    val last = side(radius.upper)
    if (last < 0) return required == BoxRelation.INSIDE
    if (first < 0 && last > 0) hints.propose {
        var lo = radius.lower.toRawBits()
        var hi = radius.upper.toRawBits()
        while (hi - lo > 1) {
            val mid = lo + (hi - lo) / 2
            if (side(Double.fromBits(mid)) < 0) lo = mid else hi = mid
        }
        IntervalSplitHint(input.name, Double.fromBits(lo))
    }
    return null
}

// P_j = b^j T_j(a/b). The largest zero is cos(pi/(2m)). For
// 0 < a/b < 1, stop at the FIRST j with cos(j*acos(a/b)) <= 0.
// A sign at m alone could belong to a later oscillation.
internal fun compareToLargestRoot(a: BigInteger, b: BigInteger, m: Int, charge: () -> Unit): Int {
    if (a.signum() <= 0) return -1
    if (a >= b) return 1
    val twiceA = a.shiftLeft(1)
    val squaredB = b * b
    var previous = BigInteger.ONE
    var current = a
    for (j in 2..m) {
        charge()
        val next = twiceA * current - squaredB * previous
        if (j < m && next.signum() <= 0) return -1
        previous = current
        current = next
    }
    return current.signum()
}
