package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal

private typealias Term = Pair<RoundedMotion, BigDecimal>

// An axis is ([lo, hi] + sum(weight * rounded translation)) / denominator.
// Keep the denominator positive and clear it in the edge determinant. Even
// a constant inverse scale such as 1/3.5 must not round a near-zero sign.
private data class Axis(
    val lo: BigDecimal, val hi: BigDecimal, val denominator: BigDecimal = BigDecimal.ONE,
    val terms: List<Term> = emptyList(),
) {
    fun reversed() = Axis(-hi, -lo, denominator, terms.map { (m, c) -> m to -c })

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
                val x = local[j]
                local[j] = local[k]
                local[k] = x.reversed()
            }
        }
        return IdealPrismFrame(local, hints)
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
        if (terms.isNotEmpty()) {
            // combine verifies monotonicity of a shared rounded prefix.
            // Distinct motions cannot be cancelled from affine bounds alone.
            val input = terms.first().first.input
            val at = RoundedMotion.combine(terms) ?: return 0
            val first = at(input.domain.lower)
            val last = at(input.domain.upper)
            val minimum = lo + minOf(first, last)
            val maximum = hi + maxOf(first, last)
            if (minimum.signum() <= 0 && maximum.signum() >= 0)
                hints?.propose { motionHint(input, at, listOf(-lo, -hi)) }
            lo = minimum
            hi = maximum
        }
        return when {
            lo.signum() > 0 -> 1
            hi.signum() < 0 -> -1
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
