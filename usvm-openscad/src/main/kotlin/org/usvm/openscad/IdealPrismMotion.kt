package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal

private typealias Term = Pair<RoundedMotion, BigDecimal>
private val halfWidth = BigDecimal("0.5")

// An axis is ([lo, hi] + sum(weight * rounded translation)) / denominator.
// Keep the denominator positive and clear it in the edge determinant. Even
// a constant inverse scale such as 1/3.5 must not round a near-zero sign.
private data class Axis(
    val lo: BigDecimal, val hi: BigDecimal, val denominator: BigDecimal = BigDecimal.ONE,
    val terms: List<Term> = emptyList(),
) {
    fun reversed() = Axis(-hi, -lo, denominator, terms.map { (m, c) -> m to -c })

    fun magnitude(multiplier: BigDecimal): FacetSpan {
        val near = if (lo.signum() <= 0 && hi.signum() >= 0) BigDecimal.ZERO else minOf(lo.abs(), hi.abs())
        return FacetSpan(near * multiplier, maxOf(lo.abs(), hi.abs()) * multiplier)
    }

    fun inverse(scale: RealInterval, shift: RealInterval, operand: Any?): Axis? {
        if (scale.lower != scale.upper || scale.lower == 0.0) return null
        val divisor = denominator * BigDecimal(scale.lower).abs()
        if (divisor.scale() > 2048 || divisor.precision() > 2048) return null
        val result = if (shift.lower == shift.upper) {
            val offset = BigDecimal(shift.lower) * denominator
            Axis(lo - offset, hi - offset, divisor, terms)
        } else {
            val motion = (operand as? AffineValue)?.motion ?: return null
            if (terms.size >= 8) return null
            Axis(lo, hi, divisor, terms + (motion to -denominator))
        }
        return if (scale.lower > 0.0) result else result.reversed()
    }
}

/** Exact pullback of a world-space box under non-mixing coordinate maps.
 * Losing this frame leaves the regular interval classifier available. */
internal class IdealPrismFrame private constructor(
    private val axes: List<Axis>, private val hints: IdealCapHints?,
) {
    companion object {
        fun original(p: VolumeAxes, hints: IdealCapHints? = null) =
            IdealPrismFrame(p.map { Axis(BigDecimal(it.lower), BigDecimal(it.upper)) }, hints)
    }

    fun inverse(scale: VolumeAxes, shift: VolumeAxes, raw: List<*>?): IdealPrismFrame? {
        val local = axes.mapIndexed { i, a -> a.inverse(scale[i], shift[i], raw?.getOrNull(i)) ?: return null }
        return IdealPrismFrame(local, hints)
    }

    fun unrotate(angles: VolumeAxes): IdealPrismFrame? {
        val local = axes.toMutableList()
        for (i in angles.indices.reversed()) {
            val a = angles[i]
            if (a.lower != a.upper || a.lower % 90.0 != 0.0) return null
            val j = (i + 1) % 3
            val k = (i + 2) % 3
            repeat(Math.floorMod((a.lower / 90.0).toInt(), 4)) {
                if (j !in local.indices || k !in local.indices) return null
                val x = local[j]
                local[j] = local[k]
                local[k] = x.reversed()
            }
        }
        return IdealPrismFrame(local, hints)
    }

    fun facetSector(n: Int): FacetSector? {
        if (axes.size != 3) return null
        val (x, y) = axes
        if (x.terms.isNotEmpty() || y.terms.isNotEmpty()) return null
        val u = x.magnitude(y.denominator)
        val v = y.magnitude(x.denominator)
        val denominator = x.denominator * y.denominator
        // The first edge ends at angle 2*pi/n. For n >= 8,
        // 6/n < tan(2*pi/n). For n = 4 one edge spans a quadrant.
        fun fits(a: FacetSpan, b: FacetSpan) =
            a.near.signum() > 0 && b.far * BigDecimal(n) <= a.near * BigDecimal(6)
        return when {
            n == 4 || fits(u, v) -> FacetSector(u, v, denominator)
            fits(v, u) -> FacetSector(v, u, denominator)
            else -> null
        }
    }

    fun suggestSplit(make: () -> IntervalSplitHint?) {
        hints?.propose(make)
    }

    // Sign of a*x + b*y + c on the entire pulled-back probe. The movement
    // along the extrusion axis never enters a planar supporting line.
    fun side(a: BigDecimal, b: BigDecimal, c: BigDecimal): Int {
        val (x, y) = axes
        var lo = c * x.denominator * y.denominator
        var hi = lo
        val terms = mutableListOf<Term>()
        fun add(axis: Axis, coefficient: BigDecimal) {
            if (coefficient.signum() == 0) return
            val first = coefficient * axis.lo
            val last = coefficient * axis.hi
            lo += minOf(first, last)
            hi += maxOf(first, last)
            for ((m, weight) in axis.terms) terms.add(m to coefficient * weight)
        }
        add(x, a * y.denominator)
        add(y, b * x.denominator)
        return sign(lo, hi, terms, open = false)
    }

    // Compare one pulled-back coordinate with both faces of a span.
    // Centering is exact, after the source has rounded the size.
    private fun extent(
        axis: Axis, size: RealInterval, motion: RoundedMotion?, centered: Boolean, open: Boolean,
    ): BoxRelation {
        if (open && axis.lo >= axis.hi) return BoxRelation.UNKNOWN
        fun side(factor: BigDecimal): Int {
            if (factor.signum() == 0) return sign(axis.lo, axis.hi, axis.terms, open)
            val weight = axis.denominator * factor
            if (size.lower != size.upper && motion != null) {
                val exact = sign(axis.lo, axis.hi, axis.terms + (motion to weight), open)
                if (exact != 0 || axis.terms.isEmpty()) return exact
                // A rounded height can oppose the translation. Even if their
                // sum is not monotone, independent bounds can clear this cap.
            }
            val a = BigDecimal(size.lower) * weight
            val b = BigDecimal(size.upper) * weight
            // A cut against an endpoint of an independent size interval
            // need not be a transition of the moving face.
            return sign(axis.lo + minOf(a, b), axis.hi + maxOf(a, b), axis.terms, open,
                suggest = size.lower == size.upper)
        }
        val lower = side(if (centered) halfWidth else BigDecimal.ZERO)
        val upper = side(if (centered) -halfWidth else -BigDecimal.ONE)
        return when {
            lower < 0 || upper > 0 -> BoxRelation.OUTSIDE
            lower > 0 && upper < 0 -> BoxRelation.INSIDE
            else -> BoxRelation.UNKNOWN
        }
    }

    fun extrusion(
        height: RealInterval, motion: RoundedMotion?, centered: Boolean, open: Boolean,
    ): BoxRelation = if (axes.size != 3) BoxRelation.UNKNOWN else extent(axes[2], height, motion, centered, open)

    fun rectangle(
        sizes: List<Pair<RealInterval, RoundedMotion?>>, centered: Boolean, open: Boolean,
    ): BoxRelation {
        if (axes.size != 2 || sizes.size != 2 || open && axes.any { it.lo >= it.hi }) return BoxRelation.UNKNOWN
        var result = BoxRelation.INSIDE
        for ((i, axis) in axes.withIndex()) {
            val (size, motion) = sizes[i]
            when (extent(axis, size, motion, centered, open)) {
                BoxRelation.OUTSIDE -> return BoxRelation.OUTSIDE
                BoxRelation.UNKNOWN -> result = BoxRelation.UNKNOWN
                BoxRelation.INSIDE -> Unit
            }
        }
        return result
    }

    private fun sign(
        low: BigDecimal, high: BigDecimal, terms: List<Term>, open: Boolean, suggest: Boolean = true,
    ): Int {
        var lo = low
        var hi = high
        if (terms.isNotEmpty()) {
            // combine verifies monotonicity of a shared rounded prefix.
            // Distinct motions cannot be cancelled from affine bounds alone.
            val input = terms.first().first.input
            val at = RoundedMotion.combine(terms) ?: return 0
            val first = at(input.domain.lower)
            val last = at(input.domain.upper)
            val minimum = lo + minOf(first, last)
            val maximum = hi + maxOf(first, last)
            if (suggest && minimum.signum() <= 0 && maximum.signum() >= 0)
                hints?.propose { motionHint(input, at, listOf(-low, -high)) }
            lo = minimum
            hi = maximum
        }
        return when {
            lo.signum() > 0 || open && lo.signum() == 0 -> 1
            hi.signum() < 0 || open && hi.signum() == 0 -> -1
            else -> 0
        }
    }
}

private data class Edge(val a: BigDecimal, val b: BigDecimal, val c: BigDecimal, val sign: Int)

/** Straight extrusion of one fixed, strictly convex polygon. Check every
 * other vertex against each edge, excluding repeated vertices, stars and
 * concavities before treating any of the edges as a supporting line. */
internal class IdealPrismMotion(
    vertices: List<VolumeAxes>, private val bottom: RealInterval, private val top: RealInterval,
    private val charge: () -> Unit,
) {
    private val edges by lazy(LazyThreadSafetyMode.NONE) { supports(vertices) }

    private fun supports(vertices: List<VolumeAxes>): List<Edge>? {
        if (vertices.size !in 3..128) return null
        val points = vertices.map { p ->
            charge()
            p.map { if (it.lower == it.upper) BigDecimal(it.lower) else return null }
        }
        var winding = 0
        return points.indices.map { i ->
            val j = (i + 1) % points.size
            val (x, y) = points[i]
            val a = y - points[j][1]
            val b = points[j][0] - x
            val c = -(a * x + b * y)
            for (k in points.indices) {
                if (k == i || k == j) continue
                charge()
                val side = (a * points[k][0] + b * points[k][1] + c).signum()
                if (side == 0 || winding != 0 && winding != side) return null
                winding = side
            }
            Edge(a, b, c, winding)
        }
    }

    fun classify(frame: IdealPrismFrame, localZ: RealInterval): BoxRelation {
        val axial = slab(localZ, bottom, top, 0.0)
        if (axial == BoxRelation.OUTSIDE) return axial
        var result = axial
        for (edge in edges ?: return BoxRelation.UNKNOWN) {
            charge()
            val side = frame.side(edge.a, edge.b, edge.c)
            if (side == -edge.sign) return BoxRelation.OUTSIDE
            if (side == 0) result = BoxRelation.UNKNOWN
        }
        return result
    }
}
