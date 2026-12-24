package org.usvm.openscad

import org.usvm.approximation.RealInterval

// Keep the source expression in the diagram leaf. Equal enclosures of
// different waves must stay distinct even after tracking has ended.
internal sealed class IdealTrigOrigin(val size: Int) : ScalarOrigin {
    // A length can combine two separately rounded paths of the same input,
    // e.g. an offset from a grid origin plus the half-width of a cell.
    data class Motion(val value: RoundedMotion) : IdealTrigOrigin(1)
    data class Wave(val angle: RoundedMotion, val sine: Boolean) : IdealTrigOrigin(1)
    data class Transform(val source: IdealTrigOrigin, val op: String, val k: Double) :
        IdealTrigOrigin(source.size + 1)
    data class Sum(val left: IdealTrigOrigin, val right: IdealTrigOrigin, val subtract: Boolean) :
        IdealTrigOrigin(left.size + right.size + 1)

    fun transform(op: String, k: Double): IdealTrigOrigin? =
        if (size < MAX_SIZE && k.isFinite()) Transform(this, op, k) else null

    companion object {
        // Bound occurrences, not just distinct subexpressions, so repeated
        // doublings cannot cause exponential expansion during hashing or SMT.
        const val MAX_SIZE = 32
    }
}

internal object IdealTrigOrigins {
    private val tracking = ThreadLocal<Boolean>()

    fun <T> withTracking(action: () -> T): T {
        if (tracking.get() == true) return action()
        tracking.set(true)
        return try {
            action()
        } finally {
            tracking.remove()
        }
    }

    fun wave(angle: AffineValue, sine: Boolean, result: Any): Any {
        if (tracking.get() != true) return result
        val origin = IdealTrigOrigin.Wave(angle.motion ?: return result, sine)
        return when (result) {
            is AffineValue -> result.copy(origin = origin)
            is RealInterval -> origin.enclose(result)
            else -> result
        }
    }

    fun linear(op: String, first: Any?, second: Any?): IdealTrigOrigin? {
        val sum = (op == "+" || op == "-") && first is AffineValue && second is AffineValue
        fun source(value: Any?): IdealTrigOrigin? {
            if (value !is AffineValue) return null
            (value.origin as? IdealTrigOrigin)?.let { return it }
            if (!sum || tracking.get() != true) return null
            return value.motion?.let { IdealTrigOrigin.Motion(it) }
        }
        val a = source(first)
        val b = source(second)
        return when {
            a != null && b != null && (op == "+" || op == "-") &&
                a.size + b.size < IdealTrigOrigin.MAX_SIZE -> IdealTrigOrigin.Sum(a, b, op == "-")
            a != null && second is Number && (op != "/" || second.toDouble() != 0.0) ->
                a.transform(op, second.toDouble())
            b != null && first is Number && op != "/" ->
                b.transform(if (op == "-") "reverseMinus" else op, first.toDouble())
            else -> null
        }
    }
}
