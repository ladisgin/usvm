package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval
import java.math.BigDecimal

/** Z support of a nonempty compact set in ideal 3D CSG. These are not bounds on a
 * CGAL conversion or an STL. */
private data class Support(val low: AffineValue, val high: AffineValue)
private class UnknownSupport : RuntimeException(null, null, false, false)
private fun unknown(): Nothing = throw UnknownSupport()
private val facts = OrderFacts()
private val zeroForm = requireNotNull(AffineValue.of(0))

// An uncorrelated interval is useful even when disjointness cannot select a
// single operand of min/max. Keep the same uncertainty in both representations.
private fun enclosure(i: RealInterval): AffineValue {
    val lo = BigDecimal(i.lower)
    val hi = BigDecimal(i.upper)
    // BigDecimal.div in Kotlin rounds to the dividend scale. The dyadic midpoint is exact.
    val mid = (lo + hi).divide(BigDecimal(2))
    return AffineValue(i, emptyMap(), mid, hi - mid)
}

private fun form(v: Any?): AffineValue = AffineValue.of(v) ?: (v as? RealInterval)?.let(::enclosure) ?: unknown()
private fun plus(a: AffineValue, b: AffineValue) =
    form(a.linear("+", b, a.bounds + b.bounds, facts))
private fun half(a: AffineValue) = form(a.linear("*", form(0.5), a.bounds * RealInterval(0.5, 0.5), facts))

private fun minForm(a: AffineValue, b: AffineValue): AffineValue {
    if (a.bounds.upper <= b.bounds.lower) return a
    if (b.bounds.upper <= a.bounds.lower) return b
    val (lo, hi) = a.subtractForm(b).exactRange(facts)
    if (hi.signum() <= 0) return a
    if (lo.signum() >= 0) return b
    return enclosure(RealInterval(minOf(a.bounds.lower, b.bounds.lower), minOf(a.bounds.upper, b.bounds.upper)))
}

private fun join(a: Support, b: Support) = Support(minForm(a.low, b.low),
    minForm(a.high.negated(), b.high.negated()).negated())

private fun translate(v: Support, dz: AffineValue) = Support(plus(v.low, dz), plus(v.high, dz))

private fun args(n: BoundsNode, vararg names: String) =
    geometryArguments(n.labels, n.values, names.toList())

private fun triple(v: Any?): List<*> = (v as? List<*>)?.takeIf { it.size == 3 } ?: unknown()

private fun matrix(n: BoundsNode): Pair<Int, AffineValue> {
    val raw = args(n, "m")["m"] as? List<*> ?: unknown()
    if (raw.size != 4) unknown()
    val m = raw.map { (it as? List<*>)?.takeIf { row -> row.size == 4 } ?: unknown() }
    fun fixed(i: Int, j: Int, target: Double): Boolean {
        val d = form(m[i][j]).bounds
        return d.lower == target && d.upper == target
    }
    for (i in 0..2) {
        if (!fixed(i, i, 1.0) && !fixed(i, i, -1.0)) unknown()
        for (j in 0..2) if (i != j && !fixed(i, j, 0.0)) unknown()
        form(m[i][3])
    }
    for (j in 0..3) if (!fixed(3, j, if (j == 3) 1.0 else 0.0)) unknown()
    return (if (fixed(2, 2, 1.0)) 1 else -1) to form(m[2][3])
}

private fun idealZ(n: BoundsNode): Support? {
    fun children() = n.children.map(::idealZ)
    fun combined() = children().filterNotNull().reduceOrNull(::join)
    return when (n.operator) {
        "union", "hull" -> {
            if (n.labels.isNotEmpty()) unknown()
            combined()
        }
        "minkowski" -> {
            val a = args(n, "convexity")
            if ("convexity" in a) {
                val v = form(a["convexity"]).bounds
                if (v.upper < 1.0) unknown()
                if (v.lower < 1.0) throw IntervalRefinement("Minkowski convexity might be below one")
            }
            // Do not conflate OpenSCAD's treatment of empty summands with a
            // mathematical sum. Only use the law for known nonempty solids.
            children().map { it ?: unknown() }.reduceOrNull { x, y ->
                Support(plus(x.low, y.low), plus(x.high, y.high))
            }
        }
        "cube" -> {
            if (n.children.isNotEmpty()) unknown()
            val a = args(n, "size", "center")
            val size = a.getOrDefault("size", 1)
            val xyz = (if (size is List<*>) triple(size) else List(3) { size }).map(::form)
            if (xyz.any { it.bounds.upper <= 0.0 }) unknown()
            if (xyz.any { it.bounds.lower <= 0.0 }) throw IntervalRefinement("Cube size might be nonpositive")
            if (a.getOrDefault("center", false) as? Boolean ?: unknown()) {
                val h = half(xyz.last())
                Support(h.negated(), h)
            } else Support(zeroForm, xyz.last())
        }
        "translate" -> {
            val v = triple(args(n, "v")["v"]).map(::form)
            combined()?.let { translate(it, v.last()) }
        }
        "multmatrix" -> {
            val (sign, dz) = matrix(n)
            combined()?.let { s ->
                translate(if (sign == 1) s else Support(s.high.negated(), s.low.negated()), dz)
            }
        }
        "rotate_extrude" -> clippedRevolutionSupports(n)?.let { Support(it.first, it.second) } ?: unknown()
        else -> unknown()
    }
}

/** Compare the ideal coordinates against the exact tolerance around the binary64
 * contract values. Rounding a difference can hide a violation at the tolerance boundary. */
private fun idealHeightRelation(extrema: Pair<RealInterval, RealInterval>, query: IntervalGeometryCheck.AxisBounds): String {
    val tolerance = BigDecimal(query.tolerance)
    fun agrees(i: RealInterval, expected: Double?): Boolean? {
        if (expected == null) return true
        val target = BigDecimal(expected)
        val low = target - tolerance
        val high = target + tolerance
        val a = BigDecimal(i.lower)
        val b = BigDecimal(i.upper)
        if (a >= low && b <= high) return true
        if (b < low || a > high) return false
        return null
    }
    val low = agrees(extrema.first, query.min)
    val high = agrees(extrema.second, query.max)
    return when {
        low == false || high == false -> "violated"
        low == true && high == true -> "satisfied"
        else -> "undetermined"
    }
}

internal fun idealCsgZObservation(
    roots: List<BoundsNode>, query: IntervalGeometryCheck.AxisBounds, refine: Boolean = false,
): JsonObject? {
    if (query.axis != 2) return null
    val support = try {
        roots.map(::idealZ).filterNotNull().reduceOrNull(::join)
    } catch (e: IntervalRefinement) {
        if (refine) throw e
        null
    } catch (_: UnknownSupport) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    } catch (_: ArithmeticException) {
        null
    } ?: return null
    val z = support.low.bounds to support.high.bounds
    val relation = idealHeightRelation(z, query)
    fun endpoints(i: RealInterval) = JsonArray().apply { add(i.lower); add(i.upper) }
    return JsonObject().apply {
        addProperty("scope", "evaluated_csg_tree")
        addProperty("semantics", "ideal_csg_without_native_meshing")
        add("attainedMinZ", endpoints(z.first))
        add("attainedMaxZ", endpoints(z.second))
        addProperty("expectedMin", query.min)
        addProperty("expectedMax", query.max)
        addProperty("tolerance", query.tolerance)
        addProperty("relation", relation)
    }
}
