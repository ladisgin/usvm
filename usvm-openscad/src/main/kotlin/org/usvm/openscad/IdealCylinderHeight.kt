package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal

/** Preserve the original Z coordinates across exact translations only.
 * In particular, cancelled affine coefficients can still carry roundoff. */
internal class IdealCapProbe(
    private val reference: RealInterval,
    private val shift: BigDecimal = BigDecimal.ZERO,
    private val suggest: ((IdealCylinderHeight, RealInterval, BigDecimal) -> Unit)? = null,
) {
    fun through(delta: AffineValue?): IdealCapProbe? {
        if (delta == null) return null
        if (delta === unchangedZ) return this
        if (delta.bounds.lower != delta.bounds.upper) return null
        return IdealCapProbe(reference, shift + BigDecimal(delta.bounds.lower), suggest)
    }

    fun classify(height: IdealCylinderHeight, radial: (BoxRelation) -> BoxRelation): BoxRelation {
        val axial = height.relation(reference, shift)
        val result = radial(axial)
        if (result == BoxRelation.UNKNOWN && axial == BoxRelation.UNKNOWN) suggest?.invoke(height, reference, shift)
        return result
    }
}

/** A positive cylinder height with at most one binary64 rounding. The
 * subsequent centering and translations belong to ideal CSG and are exact. */
internal class IdealCylinderHeight private constructor(
    private val centered: Boolean,
    private val input: RealInput?,
    private val heightAt: (Double) -> Double,
    private val minimum: BigDecimal,
    private val maximum: BigDecimal,
) {
    companion object {
        private fun BigDecimal.exactDouble() = toDouble().takeIf { it.isFinite() && BigDecimal(it).compareTo(this) == 0 }

        fun of(height: Any?, centered: Boolean): IdealCylinderHeight? {
            val form = AffineValue.of(height) ?: return null
            if (form.coefficients.size > 1 || form.bounds.lower <= 0.0) return null
            if (!form.roundedOnce && form.error.signum() != 0) return null
            val term = form.coefficients.entries.singleOrNull()
            val input = term?.key
            val slope = (term?.value ?: BigDecimal.ZERO).exactDouble() ?: return null
            val offset = form.offset.exactDouble() ?: return null
            // FMA rounds the exact affine form once. Both coefficients must
            // be representable, and we must not fuse across an earlier rounding.
            val at = { x: Double -> Math.fma(slope, x, offset) }
            val first = at(input?.domain?.lower ?: 0.0)
            val last = at(input?.domain?.upper ?: 0.0)
            if (!first.isFinite() || !last.isFinite() || minOf(first, last) <= 0.0) return null
            // Rounding to nearest preserves monotonicity for either slope.
            return IdealCylinderHeight(centered, input, at, BigDecimal(minOf(first, last)), BigDecimal(maxOf(first, last)))
        }
    }

    fun relation(reference: RealInterval, shift: BigDecimal): BoxRelation {
        val lo = BigDecimal(reference.lower) - shift
        val hi = BigDecimal(reference.upper) - shift
        val minTop = if (centered) minimum.divide(BigDecimal(2)) else minimum
        val maxTop = if (centered) maximum.divide(BigDecimal(2)) else maximum
        val minBottom = if (centered) -maxTop else BigDecimal.ZERO
        val maxBottom = if (centered) -minTop else BigDecimal.ZERO
        return when {
            lo > maxBottom && hi < minTop -> BoxRelation.INSIDE
            hi < minBottom || lo > maxTop -> BoxRelation.OUTSIDE
            else -> BoxRelation.UNKNOWN
        }
    }

    /** Locate both ends of a possible contact plateau. Hints only partition
     * the input domain. Every child must be evaluated independently. */
    fun hint(reference: RealInterval, shift: BigDecimal): IntervalSplitHint? {
        val axis = input ?: return null
        val cuts = sortedSetOf<Double>()
        for (edge in setOf(reference.lower, reference.upper)) {
            val local = BigDecimal(edge) - shift
            val target = if (centered) local.abs() * BigDecimal(2) else local
            if (target < minimum || target > maximum) continue
            transition(axis.domain) { it < target }?.let(cuts::add)
            transition(axis.domain) { it > target }?.let(cuts::add)
        }
        return if (cuts.isEmpty()) null else IntervalSplitHint(axis.name, cuts.first(), cuts.drop(1))
    }

    private fun transition(domain: RealInterval, predicate: (BigDecimal) -> Boolean): Double? {
        fun test(x: Double) = predicate(BigDecimal(heightAt(x)))
        val first = test(domain.lower)
        if (first == test(domain.upper)) return null
        // Ordered signed bits give a bounded search even across zero and
        // subnormals. This transform is its own inverse.
        fun ordered(bits: Long) = if (bits < 0) bits xor Long.MAX_VALUE else bits
        var lower = ordered(domain.lower.toRawBits())
        var upper = ordered(domain.upper.toRawBits())
        while (lower + 1 < upper) {
            val middle = (lower and upper) + ((lower xor upper) shr 1)
            if (test(Double.fromBits(ordered(middle))) == first) lower = middle else upper = middle
        }
        val cut = Double.fromBits(ordered(lower))
        return cut.takeIf { it >= domain.lower && it < domain.upper && test(Math.nextUp(it)) != first }
    }
}
