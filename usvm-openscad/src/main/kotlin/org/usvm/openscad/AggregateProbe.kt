package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

private typealias Extents = List<RealInterval>
private val guard = RealInterval(-1.0 / 128, 1.0 / 128)

private fun triple(value: Any?): Extents? {
    val list = value as? List<*> ?: return null
    if (list.size != 3) return null
    return list.map {
        val x = intervalBoundsOrNull(it) ?: (it as? Number)?.toDouble()?.takeIf(Double::isFinite)
            ?.let { v -> RealInterval(v, v) } ?: return null
        if (x.lower < -64 || x.upper > 64) return null
        x
    }
}

private fun BoundsNode.arguments(vararg positional: String): Map<String, Any?>? {
    if (labels.size != values.size || labels.any { it != null && it !is String }) return null
    return try {
        geometryArguments(labels, values, positional.toList())
    } catch (_: UnsupportedOperationException) {
        null
    }
}

private fun Map<String, Any?>.validConvexity(): Boolean {
    val n = (getOrDefault("convexity", 1) as? Number)?.toDouble() ?: return false
    return n in 1.0..128.0 && n == Math.rint(n)
}

// The existing attained-plane proof validates sizes, centering, translation
// and accumulated coordinate bounds. Admit a single solid per operand so a
// failed union or a malformed child cannot be hidden by a remote probe.
private fun cubeEnvelope(n: BoundsNode): Extents? {
    val cube = if (n.operator == "translate") {
        n.arguments("v") ?: return null
        n.children.singleOrNull() ?: return null
    } else n
    if (cube.operator != "cube" || cube.children.isNotEmpty()) return null
    cube.arguments("size", "center") ?: return null
    return List(3) { axis ->
        val (low, high) = solidAxisBounds(listOf(n), axis) ?: return null
        RealInterval(low.lower, high.upper)
    }
}

private fun envelope(parts: List<Extents>): Extents = List(3) { axis ->
    RealInterval(parts.minOf { it[axis].lower }, parts.maxOf { it[axis].upper })
}

private fun resizedCube(n: BoundsNode): Extents? {
    val args = n.arguments("newsize", "auto") ?: return null
    if (args.getOrDefault("auto", false) != false) return null
    val target = triple(args["newsize"]) ?: return null
    val child = n.children.singleOrNull()?.takeIf { it.operator == "cube" } ?: return null
    val source = cubeEnvelope(child) ?: return null
    return List(3) { axis ->
        // resize scales about the origin by target / measured extent.
        // Keep both end-plane uncertainties in the denominator.
        val (low, high) = solidAxisBounds(listOf(child), axis) ?: return null
        val width = high - low
        if (width.lower <= 0 || target[axis].lower < 0.03125) return null
        val factor = target[axis] / width
        if (factor.lower < 1.0 / 64 || factor.upper > 64) return null
        source[axis] * factor
    }
}

private fun tetrahedron(n: BoundsNode): Extents? {
    if (n.children.isNotEmpty()) return null
    val args = n.arguments("points", "faces", "convexity") ?: return null
    if (!args.validConvexity()) return null
    val points = args["points"] as? List<*> ?: return null
    val faces = args["faces"] as? List<*> ?: return null
    if (points.size != 4 || faces.size != 4) return null
    val vertices = points.map { point -> (triple(point) ?: return null).map { it + guard } }
    val opposite = mutableSetOf<Int>()
    for (face in faces) {
        if (face !is List<*> || face.size != 3) return null
        val indices = face.map {
            val index = (it as? Number)?.toDouble() ?: return null
            if (index !in 0.0..3.0 || index != Math.rint(index)) return null
            index.toInt()
        }
        val other = vertices.indices.singleOrNull { it !in indices } ?: return null
        if (!opposite.add(other)) return null
        // OpenSCAD uses clockwise faces viewed from outside. The opposite
        // vertex must lie strictly on the inward side, even after snapping.
        fun edge(end: Int) = List(3) { vertices[end][it] - vertices[indices.first()][it] }
        val u = edge(indices[1])
        val v = edge(indices[2])
        val w = edge(other)
        val determinant = (0..2).map { i ->
            val j = (i + 1) % 3
            val k = (i + 2) % 3
            w[i] * (u[j] * v[k] - u[k] * v[j])
        }.reduce(RealInterval::plus)
        if (determinant.lower <= 0) return null
    }
    return envelope(vertices)
}

/** Sufficient condition for strict separation only. A false result carries
 * no information about intersection, containment or even validity. */
internal fun outsideAggregate(node: BoundsNode, box: GeometryBox): Boolean {
    if (box.axes.size != 3 || box.distortion != 1.0 || box.translationMagnitude !in 0.0..64.0) return false
    val extent = when (node.operator) {
        "polyhedron" -> tetrahedron(node)
        "resize" -> resizedCube(node)
        "render" -> {
            if (node.arguments("convexity")?.validConvexity() != true) return false
            cubeEnvelope(node.children.singleOrNull() ?: return false)
        }
        "hull", "minkowski" -> {
            if (node.children.size !in 2..8) return false
            if (node.operator == "hull" && node.labels.isNotEmpty()) return false
            if (node.arguments("convexity")?.validConvexity() != true) return false
            val parts = node.children.map { cubeEnvelope(it) ?: return false }
            // A convex bounding box contains the convex hull of its contents.
            // Support of a Minkowski sum is bounded by the sum of supports.
            if (node.operator == "hull") envelope(parts) else List(3) { axis ->
                parts.fold(RealInterval(0.0, 0.0)) { sum, part ->
                    // Also cover omission of a summand by the native evaluator.
                    sum + RealInterval(minOf(0.0, part[axis].lower), maxOf(0.0, part[axis].upper))
                }
            }
        }
        else -> return false
    } ?: return false
    // Cube planes already include their own conversion slack. Reserve one
    // extra vertex guard for the aggregate operation and final mesh export.
    if (extent.any { maxOf(abs(it.lower), abs(it.upper)) + box.translationMagnitude > 64 }) return false
    return extent.indices.any { axis ->
        val span = extent[axis] + guard
        val probe = box.axes[axis]
        span.upper < probe.lower || span.lower > probe.upper
    }
}
