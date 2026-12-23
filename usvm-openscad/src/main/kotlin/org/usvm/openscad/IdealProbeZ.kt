package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal

private val facts = OrderFacts()
private val half = requireNotNull(AffineValue.of(.5))

// A non-translating map may propagate the reference probe only if it
// leaves Z unchanged. Null discards the relation, not the local enclosure.
internal val unchangedZ = requireNotNull(AffineValue.of(0))

private fun AffineValue.plusForm(other: AffineValue) =
    linear("+", other, bounds + other.bounds, facts) as? AffineValue

/** The probe before its first moving translation, and the shift from there
 * to the current solid. Use the affine error of every operand, including
 * those with the same coefficients but different evaluation histories. */
internal class IdealProbeZ private constructor(
    private val reference: RealInterval,
    private val shift: AffineValue,
    private val shared: SharedShift? = null,
) {
    companion object {
        fun original(axis: RealInterval, hints: IdealCapHints? = null, openInterior: Boolean = false) =
            IdealProbeZ(axis, unchangedZ, SharedShift(hints, openInterior))

        fun through(parent: IdealProbeZ?, axis: RealInterval, delta: AffineValue?): IdealProbeZ? {
            if (delta == null) return null
            if (delta === unchangedZ) return parent
            if (parent == null) return if (delta.coefficients.isEmpty()) null else IdealProbeZ(axis, delta)
            val combined = if (parent.shift === unchangedZ) delta else parent.shift.plusForm(delta) ?: return null
            return IdealProbeZ(parent.reference, combined, parent.shared?.through(delta))
        }
    }

    fun relation(height: AffineValue, centered: Boolean): BoxRelation {
        val extent = if (centered) {
            height.linear("*", half, height.bounds * half.bounds, facts) as? AffineValue ?: return BoxRelation.UNKNOWN
        } else height
        val lower = if (centered) shift.plusForm(extent.negated()) ?: return BoxRelation.UNKNOWN else shift
        val upper = shift.plusForm(extent) ?: return BoxRelation.UNKNOWN
        val result = slab(reference, lower.bounds, upper.bounds, 0.0)
        if (result != BoxRelation.UNKNOWN || shared == null || height.motion == null) return result
        return shared.relation(reference, height.motion, centered)
    }
}

/** Geometric translations add exactly. Retain the separately rounded SCAD
 * operands until the cube supplies its height. Losing this history leaves
 * the usual affine enclosure intact. */
private data class SharedShift(
    private val hints: IdealCapHints?,
    private val openInterior: Boolean,
    private val fixed: BigDecimal = BigDecimal.ZERO,
    private val terms: List<Pair<RoundedMotion, BigDecimal>> = emptyList(),
) {
    fun through(delta: AffineValue): SharedShift? {
        if (delta.bounds.lower == delta.bounds.upper)
            return copy(fixed = fixed + BigDecimal(delta.bounds.lower))
        val motion = delta.motion ?: return null
        if (terms.size >= 16) return null
        return copy(terms = terms + (motion to BigDecimal.ONE))
    }

    fun relation(probe: RealInterval, height: RoundedMotion, centered: Boolean): BoxRelation {
        if (terms.isEmpty() || terms.any { it.first.input != height.input }) return BoxRelation.UNKNOWN
        val factor = if (centered) BigDecimal("0.5") else BigDecimal.ONE
        val bottom = RoundedMotion.combine(if (centered) terms + (height to -factor) else terms)
            ?: return BoxRelation.UNKNOWN
        val top = RoundedMotion.combine(terms + (height to factor)) ?: return BoxRelation.UNKNOWN
        val domain = height.input.domain
        val lo = BigDecimal(probe.lower) - fixed
        val hi = BigDecimal(probe.upper) - fixed
        val b0 = bottom(domain.lower)
        val b1 = bottom(domain.upper)
        val t0 = top(domain.lower)
        val t1 = top(domain.upper)
        fun below(a: BigDecimal, b: BigDecimal) = if (openInterior) a <= b else a < b
        if (below(maxOf(b0, b1), lo) && below(hi, minOf(t0, t1))) return BoxRelation.INSIDE
        if (below(hi, minOf(b0, b1)) || below(maxOf(t0, t1), lo)) return BoxRelation.OUTSIDE
        hints?.propose {
            val targets = listOf(lo, hi)
            motionHint(height.input, bottom, targets) ?: motionHint(height.input, top, targets)
        }
        return BoxRelation.UNKNOWN
    }
}
