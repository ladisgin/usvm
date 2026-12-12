package org.usvm.approximation

/** Only SATISFIED establishes that the property holds everywhere in the closed box. */
enum class IntervalDecision {
    SATISFIED,
    REFINE,
    /** The evaluator cannot handle this box. Continue searching elsewhere for a witness. */
    UNKNOWN,
}

enum class IntervalSearchStatus { SATISFIED, WITNESS, INCONCLUSIVE, BUDGET_EXHAUSTED }

data class IntervalSearchResult<W : Any>(
    val status: IntervalSearchStatus,
    val witness: W?,
    val boxesChecked: Int,
    val pointsChecked: Long,
)

/** Adaptive subdivision of a product of closed intervals with finite binary64 endpoints.
 * The intervals contain all intervening real values. Both children include the split point.
 */
object IntervalSearch {
    private data class Box(val bounds: Map<String, RealInterval>, val nextAxis: Int)

    /** [assess] reasons about the entire box. [witnessAt] may return a concrete witness.
     * A successful point check never discharges the surrounding box, even if no other
     * representable point exists strictly between its endpoints.
     */
    fun <W : Any> search(
        domain: Map<String, RealInterval>,
        maxBoxes: Int,
        assess: (Map<String, RealInterval>) -> IntervalDecision,
        witnessAt: (Map<String, Double>) -> W?,
    ): IntervalSearchResult<W> {
        require(maxBoxes > 0) { "maxBoxes must be positive" }
        val names = domain.keys.toList()
        val pending = ArrayDeque<Box>()
        pending.addLast(Box(domain.toMap(), 0))
        var boxesChecked = 0
        var pointsChecked = 0L
        var unresolved = false

        fun result(status: IntervalSearchStatus, witness: W? = null) =
            IntervalSearchResult(status, witness, boxesChecked, pointsChecked)

        while (pending.isNotEmpty()) {
            if (boxesChecked == maxBoxes) return result(IntervalSearchStatus.BUDGET_EXHAUSTED)
            val (bounds, nextAxis) = pending.removeFirst()
            boxesChecked++
            val decision = assess(bounds)
            if (decision == IntervalDecision.SATISFIED) continue

            val center = bounds.mapValues { (_, interval) -> midpoint(interval) }
            val probes = if (boxesChecked == 1) {
                val lower = bounds.mapValues { it.value.lower }
                val upper = bounds.mapValues { it.value.upper }
                val rootProbes = mutableListOf(center, lower, upper)
                // Preserve the original probe order. With exactly two varying axes
                // the other two corners complete the rectangle at constant probe cost.
                val varying = bounds.filterValues { it.lower < it.upper }
                if (varying.size == 2) {
                    for ((name, interval) in varying) rootProbes += lower + (name to interval.upper)
                }
                rootProbes.distinct()
            } else {
                listOf(center)
            }
            for (probe in probes) {
                pointsChecked++
                val witness = witnessAt(probe)
                if (witness != null) return result(IntervalSearchStatus.WITNESS, witness)
            }
            if (decision == IntervalDecision.UNKNOWN) {
                unresolved = true
                continue
            }

            // Rotate axes independently of their physical units. Breadth-first processing
            // ensures an ambiguous boundary in one child cannot starve its siblings.
            var split = false
            for (offset in names.indices) {
                val axis = ((nextAxis.toLong() + offset) % names.size).toInt()
                val name = names[axis]
                val interval = bounds.getValue(name)
                val cut = center.getValue(name)
                if (cut <= interval.lower || cut >= interval.upper) continue
                val next = (axis + 1) % names.size
                pending.addLast(Box(bounds + (name to RealInterval(interval.lower, cut)), next))
                pending.addLast(Box(bounds + (name to RealInterval(cut, interval.upper)), next))
                split = true
                break
            }
            if (!split) unresolved = true
        }
        return result(if (unresolved) IntervalSearchStatus.INCONCLUSIVE else IntervalSearchStatus.SATISFIED)
    }

    private fun midpoint(interval: RealInterval): Double {
        val lo = interval.lower
        val hi = interval.upper
        // Adding +0 to a fixed negative zero would create a duplicate probe with the wrong sign.
        if (lo.toRawBits() == hi.toRawBits()) return lo
        val span = hi - lo
        return if (span.isFinite()) lo + span / 2 else lo / 2 + hi / 2
    }
}
