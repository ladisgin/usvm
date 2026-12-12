package org.usvm.approximation

/** Only SATISFIED establishes that the property holds everywhere in the closed box. */
enum class IntervalDecision {
    SATISFIED,
    REFINE,
    /** The evaluator cannot handle this box. Continue searching elsewhere for a witness. */
    UNKNOWN,
}

enum class IntervalSearchStatus { SATISFIED, WITNESS, INCONCLUSIVE, BUDGET_EXHAUSTED }

/** Optional narrowed coordinates from one possible failing path. They affect
 * search order only, never the domain used to establish a proof. */
data class IntervalAssessment(
    val decision: IntervalDecision,
    val narrowed: Map<String, RealInterval> = emptyMap(),
)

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
    private data class Box(
        val bounds: Map<String, RealInterval>,
        val nextAxis: Int = 0,
        val nextPreferred: Int = 0,
        val preferHint: Boolean = true,
    )

    /** [assess] reasons about the entire box. [witnessAt] may return a concrete witness.
     * A successful point check never discharges the surrounding box, even if no other
     * representable point exists strictly between its endpoints.
     */
    fun <W : Any> search(
        domain: Map<String, RealInterval>,
        maxBoxes: Int,
        assess: (Map<String, RealInterval>) -> IntervalDecision,
        witnessAt: (Map<String, Double>) -> W?,
    ): IntervalSearchResult<W> = searchGuided(domain, maxBoxes, { IntervalAssessment(assess(it)) }, witnessAt)

    /** Check at most one extra point per box, after the ordinary probes.
     * A hint must be contained in the box. Unmentioned coordinates keep their
     * full range and use the box midpoint for the additional probe. */
    fun <W : Any> searchGuided(
        domain: Map<String, RealInterval>,
        maxBoxes: Int,
        assess: (Map<String, RealInterval>) -> IntervalAssessment,
        witnessAt: (Map<String, Double>) -> W?,
    ): IntervalSearchResult<W> {
        require(maxBoxes > 0) { "maxBoxes must be positive" }
        val names = domain.keys.toList()
        val pending = ArrayDeque<Box>()
        pending.addLast(Box(domain.toMap()))
        var boxesChecked = 0
        var pointsChecked = 0L
        var unresolved = false

        fun result(status: IntervalSearchStatus, witness: W? = null) =
            IntervalSearchResult(status, witness, boxesChecked, pointsChecked)

        while (pending.isNotEmpty()) {
            if (boxesChecked == maxBoxes) return result(IntervalSearchStatus.BUDGET_EXHAUSTED)
            val box = pending.removeFirst()
            val bounds = box.bounds
            boxesChecked++
            val (decision, narrowed) = assess(bounds)
            if (decision == IntervalDecision.SATISFIED) continue
            for ((name, range) in narrowed) {
                val axis = bounds[name]
                require(axis != null && range.lower >= axis.lower && range.upper <= axis.upper) {
                    "Hint for $name must lie within the current box"
                }
            }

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
            val guided = if (narrowed.isEmpty()) null else center + narrowed.mapValues { (name, range) ->
                val axis = bounds.getValue(name)
                // Numeric containment treats the two signed zeros as equal.
                if (axis.lower.toRawBits() == axis.upper.toRawBits()) axis.lower else midpoint(range)
            }
            val points = if (guided == null || guided in probes) probes else probes + listOf(guided)
            for (probe in points) {
                pointsChecked++
                val witness = witnessAt(probe)
                if (witness != null) return result(IntervalSearchStatus.WITNESS, witness)
            }
            if (decision == IntervalDecision.UNKNOWN) {
                unresolved = true
                continue
            }

            // Alternate guided cuts with an independent round-robin cursor.
            // A repeatedly misleading path must never starve another dimension.
            fun split(preferred: Boolean): Boolean {
                val start = if (preferred) box.nextPreferred else box.nextAxis
                for (offset in names.indices) {
                    val axis = ((start.toLong() + offset) % names.size).toInt()
                    val name = names[axis]
                    if (preferred && name !in narrowed) continue
                    val interval = bounds.getValue(name)
                    val cut = center.getValue(name)
                    if (cut <= interval.lower || cut >= interval.upper) continue
                    val next = (axis + 1) % names.size
                    val child = if (preferred) box.copy(nextPreferred = next, preferHint = false)
                        else box.copy(nextAxis = next, preferHint = true)
                    pending.addLast(child.copy(bounds = bounds + (name to RealInterval(interval.lower, cut))))
                    pending.addLast(child.copy(bounds = bounds + (name to RealInterval(cut, interval.upper))))
                    return true
                }
                return false
            }
            if (box.preferHint && narrowed.isNotEmpty() && split(true)) continue
            if (!split(false)) unresolved = true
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
