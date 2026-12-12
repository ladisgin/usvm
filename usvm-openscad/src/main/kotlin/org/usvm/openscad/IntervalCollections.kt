package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs
import kotlin.math.truncate

/** Rules for discrete selectors and aggregates. A varying integer must not
 * silently become the selector or character at one end of the box. */
internal class IntervalCollections(private val facts: OrderFacts) {
    private fun bounds(value: Any?) = intervalNumber(value, facts)

    fun integer(value: Any?): Any? {
        if (intervalBoundsOrNull(value) == null) return value
        val x = bounds(value)
        val first = truncate(x.lower)
        if (first != truncate(x.upper)) {
            val axis = (value as? AffineValue)?.input
            val cut = if (first < 0.0) first else Math.nextDown(first + 1)
            val hint = if (axis != null && cut >= x.lower && cut < x.upper)
                IntervalSplitHint(axis.name, cut) else null
            throw IntervalRefinement("Integer conversion varies on the interval", hint)
        }
        return first
    }

    /** A varying column can still select the same row indices. Check the
     * entire image of the unsigned conversion, including interior columns.
     * Each comparison must hold on the whole box, even for correlated data. */
    fun search(args: List<Any?>, equal: (Any?, Any?) -> Boolean): List<Any?>? {
        val parameters = args.toMutableList()
        var columns: IntRange? = null
        for (i in 2 until args.size) {
            val value = args[i]
            if (intervalBoundsOrNull(value) == null) continue
            val span = bounds(value)
            val low = ValueOperations.searchIndex(span.lower)
            val high = ValueOperations.searchIndex(span.upper)
            if (low != high) {
                if (i != 3 || !canScan(args, high.toLong() - low + 1)) refine(value, span, low)
                columns = low..high
            }
            parameters[i] = low
        }
        val result = ValueOperations.search(parameters, equal)
        // Results contain only nonnegative row indices and lists thereof.
        if (columns == null) return result
        for (column in (columns.first + 1)..columns.last) {
            parameters[3] = column
            if (ValueOperations.search(parameters, equal) != result) {
                refine(args[3], bounds(args[3]), columns.first)
            }
        }
        return result
    }

    private fun refine(value: Any?, span: RealInterval, low: Int): Nothing {
        val axis = (value as? AffineValue)?.input
        val cut = Math.nextDown(low + 1.0)
        val hint = if (axis != null && cut >= span.lower && cut < span.upper)
            IntervalSplitHint(axis.name, cut) else null
        throw IntervalRefinement("Unsigned search parameter varies on the interval", hint)
    }

    private fun canScan(args: List<Any?>, count: Long): Boolean {
        fun size(v: Any?) = when (v) {
            is String -> v.length
            is List<*> -> v.size
            else -> 1
        }
        // Bound the number of extra searches and row visits in a single instruction.
        return count <= 8 && maxOf(1, size(args[0])).toLong() * maxOf(1, size(args[1])) <= 8192L / count
    }

    fun index(value: Any?, key: Any?): Any? {
        // A string key may be applied to an object containing real fields.
        if (!containsInterval(key)) return ValueOperations.apply("index", listOf(value, key))
        val span = bounds(key)
        // Avoid relying on platform-specific out-of-range unsigned casts.
        if (span.lower < Int.MIN_VALUE || span.upper > Int.MAX_VALUE)
            throw IntervalRefinement("Index outside supported integer range")
        val first = span.lower.toInt()
        val last = span.upper.toInt()
        fun numeric(v: Any?) = if (v is Number) v.toDouble().isFinite() else intervalBoundsOrNull(v) != null
        if (value is List<*> && first >= 0 && last < value.size && last - first in 1..64 &&
            (first..last).all { numeric(value[it]) }) {
            // Enclose all possible numeric elements, including interior
            // indices. Even equal endpoints need not denote the same value.
            var low = Double.POSITIVE_INFINITY
            var high = Double.NEGATIVE_INFINITY
            for (i in first..last) {
                val range = bounds(value[i])
                low = minOf(low, range.lower)
                high = maxOf(high, range.upper)
            }
            return RealInterval(low, high)
        }
        return ValueOperations.apply("index", listOf(value, integer(key)))
    }

    fun character(value: Any?): Any? = when (value) {
        is List<*> -> value.map(::character)
        else -> integer(value)
    }

    fun printable(value: Any?): Any? = when {
        value is List<*> -> value.map(::printable)
        value is ScadObject && containsInterval(value) ->
            throw UnsupportedOperationException("Cannot format an object containing continuous fields")
        intervalBoundsOrNull(value) == null -> value
        else -> {
            val x = bounds(value)
            // Numeric str rounds to a fixed number of significant digits.
            // Its rounding cells are contiguous, including at zero.
            if (ValueOperations.render(x.lower) != ValueOperations.render(x.upper)) {
                throw UnsupportedOperationException("Numeric formatting varies on the interval")
            }
            x.lower
        }
    }

    fun cross(left: Any?, right: Any?): Any? {
        if (left !is List<*> || right !is List<*> || left.size != right.size || left.size !in 2..3) return null
        fun minor(i: Int, j: Int): RealInterval {
            // Outward products include the exact value before contraction
            // as well as both rounded binary64 products.
            return bounds(left[i]) * bounds(right[j]) - bounds(left[j]) * bounds(right[i])
        }
        return if (left.size == 2) minor(0, 1) else listOf(minor(1, 2), minor(2, 0), minor(0, 1))
    }

    fun versionNumber(value: Any?): RealInterval? {
        if (value !is List<*> || value.size !in 2..3) return null
        return bounds(value[0]) * bounds(10000) + bounds(value[1]) * bounds(100) +
            bounds(if (value.size == 3) value[2] else 0)
    }

    fun lookup(key: Any?, table: Any?): RealInterval? {
        if (table !is List<*> || table.isEmpty()) return null
        val x = bounds(key)
        // The native scan keeps the first row at each key, even for
        // unsorted tables. Treat the two signs of zero as one key.
        val points = sortedMapOf<Double, RealInterval>()
        for (row in table) {
            if (row !is List<*> || row.size != 2) throw UnsupportedOperationException("Expected lookup pairs")
            val k = bounds(row[0])
            if (k.lower != k.upper) throw IntervalRefinement("Variable lookup breakpoint")
            points.putIfAbsent(if (k.lower == 0.0) 0.0 else k.lower, bounds(row[1]))
        }

        var lower = Double.POSITIVE_INFINITY
        var upper = Double.NEGATIVE_INFINITY
        fun include(value: RealInterval) {
            lower = minOf(lower, value.lower)
            upper = maxOf(upper, value.upper)
        }
        var left = points.firstKey()
        var a = points.getValue(left)
        if (x.lower <= left) include(a)
        for ((right, b) in points) {
            if (right == left) continue
            if (x.upper > left && x.lower < right) {
                val width = right - left
                if (!width.isFinite()) throw IntervalRefinement("Lookup width overflows")
                // Subtraction and division by a fixed positive value are
                // monotone, including their binary64 rounding. Keep the two
                // weighted products explicit to enclose either FMA order.
                val f = RealInterval((maxOf(left, x.lower) - left) / width,
                    (minOf(right, x.upper) - left) / width)
                include(b * f + a * (bounds(1) - f))
            }
            if (right in x.lower..x.upper) include(b)
            left = right
            a = b
        }
        if (x.upper >= left) include(a)
        return RealInterval(lower, upper)
    }

    fun randomSize(args: List<Any?>, dev: Boolean): Double? {
        if (args.any { it !is Number && intervalBoundsOrNull(it) == null }) return null
        if (args[2] is Number) return randomLength(listOf(0, 1, args[2]), dev)
        val count = bounds(args[2])
        val min = maxOf(0.0, count.lower, -count.upper)
        val max = maxOf(abs(count.lower), abs(count.upper))
        if (dev && min >= RANDOM_LIMIT) return null
        if (truncate(min) != truncate(max)) throw IntervalRefinement("Random result length varies")
        return randomLength(listOf(0, 1, max), dev)
    }

    fun random(args: List<Any?>, dev: Boolean): List<RealInterval>? {
        val max = randomSize(args, dev) ?: return null
        if (max >= 100001.0) throw UnsupportedOperationException("rands exceeds 100000 elements")
        if (max < 1.0) return emptyList()
        if (args.size != 4) throw UnsupportedOperationException("rands requires an explicit seed")
        val seed = bounds(args[3])
        if (seed.lower != seed.upper) throw IntervalRefinement("Random seed varies")
        val a = bounds(args[0])
        val b = bounds(args[1])
        val low = RealInterval(minOf(a.lower, b.lower), minOf(a.upper, b.upper))
        val high = RealInterval(maxOf(a.lower, b.lower), maxOf(a.upper, b.upper))
        val width = high - low
        // Reuse the finite generator at unit scale. Equal endpoints
        // collapse the distribution to low, already enclosed when width contains zero.
        val samples = requireNotNull(scadRandom(listOf(0, 1, max, seed.lower)))
        return samples.map { low + width * bounds(it) }
    }
}
