package org.usvm.openscad

import org.usvm.approximation.RealInterval

// Bits encode less, equal, greater, respectively. A branch intersects the remaining orders.
private const val LESS = 1
private const val EQUAL = 2
private const val GREATER = 4
private const val ALL = LESS or EQUAL or GREATER
private fun reverse(mask: Int) = ((mask and LESS) shl 2) or (mask and EQUAL) or ((mask and GREATER) shr 2)

internal class OrderSplit(val left: Any, val right: Any, val mask: Int) : RuntimeException(null, null, false, false)

internal class OrderFacts(
    private val orders: Map<Pair<Any, Any>, Int> = emptyMap(),
    private val domains: Map<RealInput, RealInterval> = emptyMap(),
) {
    fun domain(input: RealInput) = domains[input] ?: input.domain

    fun compare(op: String, a: Any?, b: Any?): Boolean? {
        fun operand(value: Any?): Any? = when (value) {
            is AffineValue -> value.input
            is Number -> value.toDouble().let { if (it == 0.0) 0.0 else it }
            else -> null
        }
        val left = operand(a) ?: return null
        val right = operand(b) ?: return null
        val mask = when (op) {
            "<" -> LESS
            ">" -> GREATER
            "<=" -> LESS or EQUAL
            ">=" -> GREATER or EQUAL
            "==" -> EQUAL
            "!=" -> LESS or GREATER
            else -> return null
        }
        val known = if (left == right) EQUAL else orders[left to right] ?: ALL
        return when {
            known and mask == 0 -> false
            known and mask == known -> true
            else -> throw OrderSplit(left, right, mask)
        }
    }

    fun assume(split: OrderSplit, truth: Boolean): OrderFacts {
        val (left, right) = split.left to split.right
        val old = orders[left to right] ?: ALL
        val mask = old and if (truth) split.mask else (ALL xor split.mask)
        val nextOrders = orders + ((left to right) to mask) + ((right to left) to reverse(mask))
        var nextDomains = domains
        fun narrow(input: Any, other: Any, allowed: Int) {
            if (input !is RealInput) return
            val range = when (other) {
                is RealInput -> domain(other)
                is Double -> RealInterval(other, other)
                else -> return
            }
            val current = domain(input)
            // Keep strict endpoints closed; their strictness is retained by the order mask.
            val lo = if (allowed and LESS == 0) maxOf(current.lower, range.lower) else current.lower
            val hi = if (allowed and GREATER == 0) minOf(current.upper, range.upper) else current.upper
            nextDomains = nextDomains + (input to RealInterval(lo, hi))
        }
        narrow(left, right, mask)
        narrow(right, left, reverse(mask))
        return OrderFacts(nextOrders, nextDomains)
    }
}
