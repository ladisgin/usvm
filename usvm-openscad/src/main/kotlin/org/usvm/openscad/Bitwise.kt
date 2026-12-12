package org.usvm.openscad

// Value.cc truncates before converting to int64_t. A conversion outside
// its representable range has no portable C++ result; do not silently clamp it.
internal fun bitwise(op: String, a: Any?, b: Any?): Double? {
    fun operand(value: Number): Long {
        val x = value.toDouble()
        if (!x.isFinite() || x < Long.MIN_VALUE.toDouble() || x >= -Long.MIN_VALUE.toDouble()) {
            throw UnsupportedOperationException("Bitwise operand outside signed 64-bit range")
        }
        return x.toLong()
    }
    if (a !is Number) return null
    if (op == "~") return operand(a).inv().toDouble()
    if (b !is Number) return null
    val x = operand(a)
    val y = operand(b)
    return when (op) {
        "&" -> x and y
        "|" -> x or y
        "<<" -> if (y in 0L..63L) x shl y.toInt() else return null
        ">>" -> if (y in 0L..63L) x shr y.toInt() else return null
        else -> error("Unknown bitwise operator: $op")
    }.toDouble()
}
