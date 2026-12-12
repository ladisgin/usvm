package org.usvm.openscad

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.ceil

/** OpenSCAD 2026 CurveDiscretizer for a full circle, with optional experimental $fe. */
internal fun circularFragments(args: List<Any?>): Double {
    fun value(index: Int) = (args[index] as? Number)?.toDouble()
        ?: throw UnsupportedOperationException("fragments requires numeric arguments")
    val r = value(0)
    val fn = value(1).coerceAtLeast(0.0)
    if (r < 1.0 / 1048576 || !fn.isFinite()) return 3.0
    val count = if (fn > 0) ceil(fn.coerceAtLeast(3.0)) else {
        val fe = if (args.getOrNull(4) == null) 0.0 else value(4).coerceAtLeast(0.0)
        if (!fe.isFinite()) return 3.0
        if (fe >= 1.0 / 1048576) {
            val ratio = fe / r
            val sides = if (ratio < 1.0) PI / acos(1.0 - ratio) else 0.0
            val capped = minOf(sides, 360.0 / 0.01, r * 2 * PI / 0.01)
            maxOf(8.0, 4.0 * ceil(capped / 4.0))
        } else {
            val fa = value(2).coerceAtLeast(0.01)
            val fs = value(3).coerceAtLeast(0.01)
            ceil(minOf(360.0 / fa, r * 2 * PI / fs).coerceAtLeast(5.0))
        }
    }
    if (!r.isFinite() || count !in 3.0..Int.MAX_VALUE.toDouble()) {
        throw UnsupportedOperationException("fragments outside the native integer range")
    }
    return count
}
