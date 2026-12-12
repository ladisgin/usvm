package org.usvm.openscad

internal val intervalTypeTests = setOf("is_undef", "is_num", "is_string", "is_bool", "is_list", "is_object", "is_function")

/** A type test often has a single answer even when the value has many possible
 * representations. Operands have already run, including assertions and calls.
 * Return null to request normal evaluation and, if necessary, subdivision. */
internal fun intervalTypeProbe(test: String, op: String, args: List<Any?>, facts: OrderFacts): Boolean? {
    fun numeric(v: Any?) = v is Number || intervalBoundsOrNull(v) != null
    fun matches(v: Any?) = if (test == "is_num" && intervalBoundsOrNull(v) != null) true
        else ValueOperations.apply(test, listOf(v)) == true
    return when (op) {
        "str", "chr" -> if (args.all(::numeric)) test == "is_string" else null
        // A range is a distinct type in OpenSCAD. It is neither a list nor undef.
        "range" -> if (args.all(::numeric)) false else null
        "index" -> {
            val items = args[0] as? List<*> ?: return null
            if (intervalBoundsOrNull(args[1]) == null) return null
            val key = intervalNumber(args[1], facts)
            if (key.lower < Int.MIN_VALUE || key.upper > Int.MAX_VALUE) return null
            val low = key.lower.toInt()
            val high = key.upper.toInt()
            val first = matches(items.getOrNull(low))
            if ((low < 0 || high >= items.size) && matches(null) != first) return null
            val from = maxOf(0, low)
            val through = minOf(items.lastIndex, high)
            if (through - from > 4096) return null
            for (i in from..through) if (matches(items[i]) != first) return null
            first
        }
        else -> null
    }
}
