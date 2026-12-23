package org.usvm.openscad

/** A terminal answer for the original full-dimensional probe only.
 * Equality covers a face but cannot create positive-volume overlap.
 * Neither conclusion supplies a strict interior/exterior neighbourhood
 * for a sub-probe or for another Boolean operation. */
internal class IdealBoxContact(
    private val sizes: VolumeAxes,
    private val centered: Boolean,
    private val inputs: List<RealInput?>,
) : IdealProbeContact {
    override fun check(query: IntervalGeometryCheck.Probe, hints: IdealCapHints): Boolean? {
        val overlap = query.partialOverlap || query.required == BoxRelation.OUTSIDE
        val wantMaterial = query.required == BoxRelation.INSIDE
        var certain = true
        var split: IntervalSplitHint? = null
        for ((i, axis) in query.box.axes.withIndex()) {
            val (lo, hi) = axis
            // Compare the full size to twice the distance from the
            // centre. Doubling a bounded binary64 coordinate is exact.
            val threshold = if (centered) {
                2.0 * if (overlap) maxOf(-hi, lo) else maxOf(-lo, hi)
            } else {
                val pastBottom = if (overlap) hi > 0.0 else lo >= 0.0
                if (!pastBottom) return !wantMaterial
                if (overlap) lo else hi
            }
            fun enough(size: Double) = if (overlap) size > threshold else size >= threshold
            if (!enough(sizes[i].upper)) return !wantMaterial
            if (enough(sizes[i].lower)) continue
            certain = false
            // Only a direct dimension has the same cut in input space.
            // The solver rechecks the complete tree on each side.
            val input = inputs[i] ?: continue
            val cut = if (overlap) threshold else Math.nextDown(threshold)
            if (split == null && cut >= input.domain.lower && cut < input.domain.upper)
                split = IntervalSplitHint(input.name, cut)
        }
        if (certain) return wantMaterial
        hints.propose { split }
        return null
    }
}
