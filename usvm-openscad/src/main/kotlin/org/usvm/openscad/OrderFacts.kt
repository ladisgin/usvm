package org.usvm.openscad

import org.usvm.approximation.RealInterval
import org.usvm.approximation.RealPathTerm

// Bits encode less, equal, greater, respectively. A branch intersects the remaining orders.
private const val LESS = 1
private const val EQUAL = 2
private const val GREATER = 4
private const val ALL = LESS or EQUAL or GREATER
private fun reverse(mask: Int) = ((mask and LESS) shl 2) or (mask and EQUAL) or ((mask and GREATER) shr 2)

// Compose x:y and y:z. Opposite directions allow any order of the endpoints.
// Along a monotone chain, equality survives only if both links permit it.
private fun compose(first: Int, second: Int): Int {
    if (first == EQUAL) return second
    if (second == EQUAL) return first
    val directions = (first or second) and (LESS or GREATER)
    return if (directions == (LESS or GREATER)) ALL else directions or (first and second and EQUAL)
}

internal class OrderSplit(
    val left: Any, val right: Any, val mask: Int, val numeric: NumericSplit? = null,
) : RuntimeException(null, null, false, false) {
    // The order graph retains strict endpoints in its closed bounds. If
    // only equality changes the branch, separate that endpoint from the
    // rest of the input box. Never use a path-narrowed domain for the cut.
    fun endpointHint(includeInterior: Boolean = false): IntervalSplitHint? = when {
        left is RealInput && right is Double -> boundary(left, right, mask, includeInterior)
        right is RealInput && left is Double -> boundary(right, left, reverse(mask), includeInterior)
        else -> null
    }

    private fun boundary(input: RealInput, edge: Double, order: Int, includeInterior: Boolean): IntervalSplitHint? {
        val domain = input.domain
        if (!edge.isFinite() || domain.lower >= domain.upper) return null
        fun accepts(relation: Int) = order and relation != 0
        val cut = when {
            edge == domain.lower && accepts(EQUAL) != accepts(GREATER) -> domain.lower
            edge == domain.upper && accepts(EQUAL) != accepts(LESS) -> Math.nextDown(domain.upper)
            // In a product, bisecting an unrelated coordinate can duplicate
            // the same pending branch. Cut on the guard's own axis instead.
            includeInterior && domain.lower < edge && edge < domain.upper ->
                if (accepts(LESS) != accepts(EQUAL)) Math.nextDown(edge) else edge
            else -> return null
        }
        return IntervalSplitHint(input.name, cut)
    }
}

internal class OrderFacts(
    private val orders: Map<Any, Map<Any, Int>> = emptyMap(),
    private val domains: Map<RealInput, RealInterval> = emptyMap(),
    val numericPath: NumericPath? = null,
) {
    fun domain(input: RealInput) = domains[input] ?: input.domain

    /** A probe may use a corner of the current path while the proof and both
     * children still cover the original box. No constraint is added here. */
    fun probeBounds(upperEndpoints: Map<RealInput, Boolean> = emptyMap()): Map<String, RealInterval> {
        val result = domains.mapKeysTo(linkedMapOf()) { it.key.name }
        fun endpoint(input: RealInput, upper: Boolean) {
            val range = domain(input)
            val value = if (upper) range.upper else range.lower
            result[input.name] = RealInterval(value, value)
        }
        if (upperEndpoints.isNotEmpty()) {
            for ((input, upper) in upperEndpoints) endpoint(input, upper)
            return result
        }
        // A strict order on identical domains leaves both closed intervals
        // unchanged. The midpoint and both diagonal probes keep x == y.
        for ((left, adjacent) in orders) {
            if (left !is RealInput || left in domains) continue
            for ((right, mask) in adjacent) {
                if (right !is RealInput || right in domains || left.domain != right.domain || mask and EQUAL != 0) continue
                endpoint(left, mask == GREATER)
                endpoint(right, mask != GREATER)
                return result
            }
        }
        return result
    }

    // Closed bounds retain a zero endpoint after a strict comparison. Check
    // existing path facts without creating a new branch for an unguarded division.
    fun excludesZero(input: RealInput): Boolean {
        val range = domain(input)
        if (range.lower > 0.0 || range.upper < 0.0) return true
        val direct = orders[input]?.get(0.0) ?: ALL
        return direct and EQUAL == 0 || implied(input, 0.0) and EQUAL == 0
    }

    fun compare(op: String, a: Any?, b: Any?, split: Boolean = true): Boolean? {
        fun operand(value: Any?): Any? = when (value) {
            is AffineValue -> value.input ?: value.pathTerm
            is Number -> value.toDouble().let { if (it == 0.0) 0.0 else it }
            else -> null
        }
        // Reuse a path constraint on x and y for x-y compared with zero.
        // A missing constraint leaves the original refinement policy intact.
        val difference = when {
            a is AffineValue && b is Number && b.toDouble() == 0.0 -> a.differenceInputs()
            b is AffineValue && a is Number && a.toDouble() == 0.0 -> b.differenceInputs()?.let { it.second to it.first }
            else -> null
        }
        val left = difference?.first ?: operand(a) ?: return null
        val right = difference?.second ?: operand(b) ?: return null
        val mask = when (op) {
            "<" -> LESS
            ">" -> GREATER
            "<=" -> LESS or EQUAL
            ">=" -> GREATER or EQUAL
            "==" -> EQUAL
            "!=" -> LESS or GREATER
            else -> return null
        }
        fun decide(known: Int): Boolean? = when {
            known and mask == 0 -> false
            known and mask == known -> true
            else -> null
        }
        val direct = if (left == right) EQUAL else orders[left]?.get(right) ?: ALL
        val answer = decide(direct) ?: decide(implied(left, right))
        if (answer != null || !split) return answer
        val simple = difference == null && left !is RealPathTerm && right !is RealPathTerm
        numericPath?.compare(op, left, right, mask, simple)?.let { return it }
        // On an unsupported or inconclusive query keep the original refinement policy.
        if (!simple) return null
        throw OrderSplit(left, right, mask)
    }

    // Compute just the requested row of the closure before forking. Intersect
    // all paths from left. Each vertex can lose at most three bits.
    private fun implied(left: Any, right: Any): Int {
        if (left !in orders || right !in orders) return ALL
        val known = mutableMapOf(left to EQUAL)
        val pending = ArrayDeque<Any>()
        pending.addLast(left)
        while (pending.isNotEmpty()) {
            val via = pending.removeFirst()
            val first = known.getValue(via)
            for ((end, second) in orders.getValue(via)) {
                val before = known[end] ?: ALL
                val after = before and compose(first, second)
                if (after == 0) return ALL // Inconsistent assumptions. Leave the decision to the existing split.
                if (after == before) continue
                known[end] = after
                pending.addLast(end)
            }
        }
        return known[right] ?: ALL
    }

    fun assume(split: OrderSplit, truth: Boolean): OrderFacts {
        val (left, right) = split.left to split.right
        val old = orders[left]?.get(right) ?: ALL
        val mask = old and if (truth) split.mask else (ALL xor split.mask)
        val nextOrders = orders.toMutableMap()
        nextOrders[left] = orders[left].orEmpty() + (right to mask)
        nextOrders[right] = orders[right].orEmpty() + (left to reverse(mask))
        val nextDomains = domains.toMutableMap()
        val changed = ArrayDeque<RealInput>()
        fun currentDomain(input: RealInput) = nextDomains[input] ?: input.domain
        fun narrow(input: Any, other: Any, allowed: Int) {
            if (input !is RealInput) return
            val range = when (other) {
                is RealInput -> currentDomain(other)
                is Double -> RealInterval(other, other)
                else -> return
            }
            val current = currentDomain(input)
            // Keep strict endpoints closed; their strictness is retained by the order mask.
            val lo = if (allowed and LESS == 0) maxOf(current.lower, range.lower) else current.lower
            val hi = if (allowed and GREATER == 0) minOf(current.upper, range.upper) else current.upper
            // A contradictory path cannot exclude any concrete input. Keep
            // the prior enclosure instead of constructing an empty interval.
            if (lo > hi || (lo == current.lower && hi == current.upper)) return
            nextDomains[input] = RealInterval(lo, hi)
            changed.addLast(input)
        }
        narrow(left, right, mask)
        narrow(right, left, reverse(mask))
        // A comparison discharged by transitivity no longer calls assume.
        // Propagate each tightened bound to its neighbours here instead.
        while (changed.isNotEmpty()) {
            val via = changed.removeFirst()
            for ((neighbour, relation) in nextOrders.getValue(via)) {
                narrow(neighbour, via, reverse(relation))
            }
        }
        return OrderFacts(nextOrders, nextDomains, numericPath?.follow(split.numeric, truth))
    }
}
