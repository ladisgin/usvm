package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.math.abs

// This certificate concerns a regularized mathematical difference of a single filled polygon
// and a rectangle, swept about the axis. It deliberately makes NO claim about Clipper cleaning,
// OpenSCAD's same-side input check, manifoldness, or retention of facets in a native STL.
private class UnsupportedSweep : RuntimeException(null, null, false, false)
private fun decline(): Nothing = throw UnsupportedSweep()
private fun need(test: Boolean) { if (!test) decline() }
private val independent = OrderFacts()
private fun affine(x: Any?): AffineValue {
    val v = AffineValue.of(x) ?: (x as? RealInterval)?.takeIf { it.lower == it.upper }?.let {
        AffineValue.of(it.lower)
    } ?: decline()
    need(maxOf(abs(v.bounds.lower), abs(v.bounds.upper)) <= 512.0)
    return v
}

private fun scalar(x: Any?): Double = affine(x).bounds.let { need(it.lower == it.upper); it.lower }
private fun BoundsNode.arguments(names: List<String>, extra: Set<String> = emptySet()): Map<String, Any?> {
    need(labels.size == values.size && labels.all { it == null || it is String })
    return geometryArguments(labels, values, names, extra)
}

// Only remove empty/unary grouping; don't change the operand ordering of difference.
private fun BoundsNode.groupedLeaf(): BoundsNode? {
    if (operator != "union") return this
    need(labels.isEmpty() && values.isEmpty())
    var child: BoundsNode? = null
    for (part in children) {
        val next = part.groupedLeaf() ?: continue
        need(child == null)
        child = next
    }
    return child
}

private fun arith(op: String, a: AffineValue, b: AffineValue): AffineValue {
    val range = when (op) {
        "+" -> a.bounds + b.bounds
        "*" -> a.bounds * b.bounds
        else -> decline()
    }
    return a.linear(op, b, range, independent) as? AffineValue ?: decline()
}

// Translation of a single rectangle. Its right edge may be correlated with its width.
private fun maskRight(node: BoundsNode): Double {
    var n = node.groupedLeaf() ?: decline()
    var tx = affine(0.0)
    if (n.operator == "multmatrix" || n.operator == "translate") {
        if (n.operator == "translate") {
            val v = n.arguments(listOf("v"))["v"] as? List<*> ?: decline()
            need(v.size in 2..3 && (v.size == 2 || scalar(v[2]) == 0.0))
            tx = affine(v[0])
            affine(v[1])
        } else {
            val matrix = n.arguments(listOf("m"))["m"] as? List<*> ?: decline()
            need(matrix.size == 4)
            for (i in 0..3) {
                val row = matrix[i] as? List<*> ?: decline()
                need(row.size == 4)
                for (j in 0..3) {
                    if (j == 3 && i < 2) {
                        val t = affine(row[j])
                        if (i == 0) tx = t
                    } else need(scalar(row[j]) == if (i == j) 1.0 else 0.0)
                }
            }
        }
        n = n.children.singleOrNull()?.groupedLeaf() ?: decline()
    }
    need(n.operator == "square" && n.children.isEmpty())
    val args = n.arguments(listOf("size", "center"))
    val size = args.getOrDefault("size", 1)
    val (width, height) = if (size is List<*>) {
        need(size.size == 2)
        affine(size[0]) to affine(size[1])
    } else affine(size) to affine(size)
    need(width.bounds.lower > 0 && height.bounds.lower > 0)
    val center = args.getOrDefault("center", false) as? Boolean ?: decline()
    return arith("+", tx, if (center) arith("*", width, affine(0.5)) else width).bounds.upper
}

private data class Vertex(val x: AffineValue, val y: AffineValue)
private fun difference(a: AffineValue, b: AffineValue): RealInterval =
    a.subtractForm(b).enclose(independent, a.bounds - b.bounds)

private fun RealInterval.maxMagnitude() = maxOf(abs(lower), abs(upper))
private fun slack(reference: AffineValue, delta: Double) = reference.copy(
    bounds = reference.bounds + RealInterval(-delta, delta),
    error = reference.error + BigDecimal(delta), input = null, roundedOnce = false,
    // The crossing is enclosed relative to a vertex, not equal to it.
    origin = null, motion = null,
)

// On an edge strictly crossing x=cut, the crossing height lies between its endpoints.
// With respect to endpoint a, its displacement is (cut-ax)/(bx-ax)*(by-ay).
// Taking the better endpoint keeps an affine reference to the moving extremum.
private fun crossing(a: Vertex, b: Vertex, cut: Double): AffineValue {
    fun distance(p: Vertex, q: Vertex): Double {
        val t = (RealInterval(cut, cut) - p.x.bounds) / difference(q.x, p.x)
        return (RealInterval(0.0, minOf(1.0, t.maxMagnitude())) * difference(q.y, p.y)).maxMagnitude()
    }
    val da = distance(a, b)
    val db = distance(b, a)
    return if (da <= db) slack(a.y, da) else slack(b.y, db)
}

private fun sweep(n: BoundsNode): Pair<AffineValue, AffineValue> {
    need(n.operator == "rotate_extrude" && n.labels.none { it == null })
    val args = n.arguments(listOf("angle", "convexity"), setOf("\$fn", "\$fa", "\$fs"))
    need(scalar(args.getOrDefault("angle", 360)) == 360.0)
    val facets = scalar(args["\$fn"])
    need(facets in 3.0..256.0 && facets == Math.rint(facets))
    for (key in listOf("\$fs", "\$fa", "convexity")) if (key in args) need(scalar(args[key]) > 0)
    val diff = n.children.singleOrNull()?.groupedLeaf() ?: decline()
    need(diff.operator == "difference" && diff.labels.isEmpty() && diff.values.isEmpty() && diff.children.size == 2)
    val poly = diff.children[0].groupedLeaf() ?: decline()
    need(poly.operator == "polygon" && poly.children.isEmpty())
    val points = poly.arguments(listOf("points"))["points"] as? List<*> ?: decline()
    need(points.size in 3..256)
    val vertices = points.map {
        val p = it as? List<*> ?: decline()
        need(p.size == 2)
        Vertex(affine(p[0]), affine(p[1]))
    }

    // A positive-radius section strictly outside the subtractor. Moving a little away from
    // the axis avoids testing exactly through an axial vertex. This is only a choice of
    // witness; its distance from the edge is included in the computed support error.
    val cut = maxOf(0.0, maskRight(diff.children[1])) + 1.0 / 65536
    val right = vertices.map {
        when {
            it.x.bounds.lower > cut -> true
            it.x.bounds.upper < cut -> false
            else -> decline()
        }
    }
    val hits = vertices.indices.mapNotNull { i ->
        val j = (i+1) % vertices.size
        if (right[i] == right[j]) null else crossing(vertices[i], vertices[j], cut)
    }.sortedBy { it.bounds.lower }
    need(hits.size == 2 && difference(hits[1], hits[0]).boundsPositive())

    // With just two transversal crossings, the open segment has odd winding. It lies in
    // the interior under both even-odd and nonzero filling. Every global y lies between
    // the extrema of the input vertices. Combine these outer bounds with the two attained
    // crossing heights, measuring each bound relative to that same affine reference.
    val (lo, hi) = hits
    val down = maxOf(0.0, -vertices.minOf { difference(it.y, lo).lower })
    val up = maxOf(0.0, vertices.maxOf { difference(it.y, hi).upper })
    return slack(lo, down) to slack(hi, up)
}

private fun RealInterval.boundsPositive() = lower > 0

internal fun clippedRevolutionSupports(n: BoundsNode): Pair<AffineValue, AffineValue>? = try {
    sweep(n)
} catch (_: UnsupportedSweep) {
    null
} catch (_: UnsupportedOperationException) {
    null
} catch (_: ArithmeticException) {
    null
}
