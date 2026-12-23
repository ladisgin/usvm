package org.usvm.openscad

import org.usvm.approximation.RealInterval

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
internal class IdealProbeZ(private val reference: RealInterval, private val shift: AffineValue) {
    companion object {
        fun through(parent: IdealProbeZ?, axis: RealInterval, delta: AffineValue?): IdealProbeZ? {
            if (delta == null) return null
            if (delta === unchangedZ) return parent
            if (parent == null) return if (delta.coefficients.isEmpty()) null else IdealProbeZ(axis, delta)
            return parent.shift.plusForm(delta)?.let { IdealProbeZ(parent.reference, it) }
        }
    }

    fun relation(height: AffineValue, centered: Boolean): BoxRelation {
        val extent = if (centered) {
            height.linear("*", half, height.bounds * half.bounds, facts) as? AffineValue ?: return BoxRelation.UNKNOWN
        } else height
        val lower = if (centered) shift.plusForm(extent.negated()) ?: return BoxRelation.UNKNOWN else shift
        val upper = shift.plusForm(extent) ?: return BoxRelation.UNKNOWN
        return slab(reference, lower.bounds, upper.bounds, 0.0)
    }
}
