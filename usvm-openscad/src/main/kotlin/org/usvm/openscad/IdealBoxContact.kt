package org.usvm.openscad

private val independent = OrderFacts()

/** Dimensions of a validated, untransformed OpenSCAD cube. */
internal class IdealBoxContact(
    private val sizes: VolumeAxes,
    private val centered: Boolean,
    private val axes: List<*>,
) : IdealProbeContact {
    // Compare the solids themselves, not their outer envelopes. With the
    // same alignment each face moves outwards with size. For overlapping
    // ranges, replay identity or bound the difference including roundoff.
    fun fits(cutter: IdealBoxContact): Boolean = centered == cutter.centered && sizes.indices.all { i ->
        if (sizes[i].upper <= cutter.sizes[i].lower) return@all true
        val a = axes[i] as? AffineValue ?: return@all false
        val b = cutter.axes[i] as? AffineValue ?: return@all false
        a.motion != null && a.motion == b.motion ||
            a.subtractForm(b).exactRange(independent).second.signum() <= 0
    }

    // A terminal answer for the original full-dimensional probe only.
    // Equality covers a face but cannot create positive-volume overlap.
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
            val input = (axes[i] as? AffineValue)?.input ?: continue
            val cut = if (overlap) threshold else Math.nextDown(threshold)
            if (split == null && cut >= input.domain.lower && cut < input.domain.upper)
                split = IntervalSplitHint(input.name, cut)
        }
        if (certain) return wantMaterial
        hints.propose { split }
        return null
    }
}
