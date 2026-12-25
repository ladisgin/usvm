package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

private typealias ProfileEnvelope = List<RealInterval>
private val fragmentOptions = setOf("\$fn", "\$fa", "\$fs", "\$fe")
private val halfSize = RealInterval(0.5, 0.5)
private const val profileLimit = 4096.0

private fun RealInterval.extent() = maxOf(abs(lower), abs(upper))

private fun dimension(v: Any?): RealInterval? {
    val x = intervalBoundsOrNull(v) ?: (v as? Number)?.toDouble()?.takeIf { it.isFinite() }
        ?.let { RealInterval(it, it) } ?: return null
    return x.takeIf { it.extent() <= profileLimit }
}

// In OpenSCAD 2021.01 the only positional circle parameter is r, even
// after named d and fragment settings. With a numeric diameter a Boolean
// or undefined radius has no effect. Keep rejecting repeated parameters
// and conflicting numeric radii rather than suppressing their diagnostics.
internal fun idealCircleArguments(node: BoundsNode): Map<String, Any?> {
    val index = node.labels.indexOf(null)
    val diameter = node.labels.indexOf("d")
    val placeholder = index >= 0 && diameter >= 0 && dimension(node.values[diameter]) != null &&
        (node.values[index] == null || node.values[index] is Boolean)
    val labels = if (placeholder) node.labels.map { it ?: "r" } else node.labels
    val args = geometryArguments(labels, node.values, listOf("r"), fragmentOptions + "d")
    return if (placeholder) args - "r" else args
}

private fun pair(v: Any?): ProfileEnvelope? {
    if (v !is List<*>) return List(2) { dimension(v) ?: return null }
    if (v.size != 2) return null
    return v.map { dimension(it) ?: return null }
}

private fun span(length: RealInterval, centered: Boolean): RealInterval {
    if (!centered) return RealInterval(0.0, length.upper)
    val radius = (length * halfSize).upper
    return RealInterval(-radius, radius)
}

// Every possible face and its filled interior are in the convex hull of the
// vertices. Enclose even unused points. This does not validate topology.
private fun pointEnvelope(raw: Any?, dim: Int, charge: () -> Unit): ProfileEnvelope? {
    if (raw !is List<*> || raw.isEmpty()) return null
    val lower = DoubleArray(dim) { Double.POSITIVE_INFINITY }
    val upper = DoubleArray(dim) { Double.NEGATIVE_INFINITY }
    for (vertex in raw) {
        charge()
        if (vertex !is List<*> || vertex.size != dim) return null
        for (i in 0 until dim) {
            val x = dimension(vertex[i]) ?: return null
            lower[i] = minOf(lower[i], x.lower)
            upper[i] = maxOf(upper[i], x.upper)
        }
    }
    return List(dim) { RealInterval(lower[it], upper[it]) }
}

private fun extrusionHeight(args: Map<String, Any?>): RealInterval? {
    val height = dimension(args.getOrDefault("height", 100)) ?: return null
    val center = (args["center"] ?: false) as? Boolean ?: return null
    return if (height.lower <= 0) null else span(height, center)
}

private fun linearArgs(node: BoundsNode) = geometryArguments(node.labels, node.values, listOf("height"),
    fragmentOptions + setOf("center", "convexity", "twist", "slices", "scale"))

internal fun idealExtrusionHeight(node: BoundsNode) = extrusionHeight(linearArgs(node))

private fun extrusion(profile: ProfileEnvelope, args: Map<String, Any?>): ProfileEnvelope? {
    val height = extrusionHeight(args) ?: return null
    val scale = pair(args["scale"] ?: 1) ?: return null
    val twist = dimension(args["twist"] ?: 0) ?: return null
    if (scale.any { it.lower < 0 }) return null
    val xy = if (twist.extent() == 0.0) {
        // Include the entire path from unit scale to the top, including a zero cap.
        profile.zip(scale) { axis, factor ->
            axis * RealInterval(minOf(1.0, factor.lower), maxOf(1.0, factor.upper))
        }
    } else {
        // Rotation preserves norm. The larger scale bounds either order of
        // rotation and anisotropic scaling throughout the sweep.
        val (x, y) = profile.map { RealInterval(it.extent(), it.extent()) }
        val r = (x * x + y * y).sqrt() * RealInterval(0.0, maxOf(1.0, scale.maxOf { it.upper }))
        List(2) { RealInterval(-r.upper, r.upper) }
    }
    return xy + height
}

// For a convex polygon containing a disk (c,r), every supporting
// line is at distance >= r from c. Dilation about c by 1 + d/r
// moves each line by at least d, enclosing even acute miter tips.
// Only use a rectangle known to be a member of the hull. Its
// bounding box alone would not establish an inscribed disk.
private fun expandedHull(
    offset: BoundsNode, bounds: ProfileEnvelope, delta: RealInterval, charge: () -> Unit,
): ProfileEnvelope? {
    var hull = offset.children.singleOrNull() ?: return null
    while (hull.operator == "union" && hull.labels.isEmpty()) {
        charge()
        hull = hull.children.singleOrNull() ?: return null
    }
    if (hull.operator != "hull" || hull.labels.isNotEmpty()) return null
    fun rectangle(node: BoundsNode): ProfileEnvelope? {
        charge()
        if (node.operator == "union" && node.labels.isEmpty()) return node.children.firstNotNullOfOrNull(::rectangle)
        val square = if (node.operator == "translate") node.children.singleOrNull() ?: return null else node
        if (square.operator != "square" || square.children.isNotEmpty()) return null
        val args = geometryArguments(square.labels, square.values, listOf("size", "center"))
        val size = pair(args.getOrDefault("size", 1)) ?: return null
        val radius = (size.minBy { it.lower } * halfSize).lower
        if (radius <= 0.0 || delta.upper > radius * profileLimit) return null
        val middle = when (args.getOrDefault("center", false)) {
            true -> List(2) { RealInterval(0.0, 0.0) }
            false -> size.map { it * halfSize }
            else -> return null
        }
        val center = if (square === node) middle else volumeMap(node, 2).forward(middle)
        val growth = RealInterval(0.0, delta.upper) / RealInterval(radius, radius)
        return bounds.zip(center) { axis, c -> axis + (axis - c) * growth }
    }
    return hull.children.firstNotNullOfOrNull(::rectangle)
}

/** Outer bounds only, in the local coordinates of the ideal CSG before meshing.
 * [child] must enclose *all* children of the operation, or be null if unknown.
 * An overlap with this box can never establish positive volume. */
internal fun idealProfileEnvelope(
    node: BoundsNode, child: List<RealInterval>?, charge: () -> Unit,
): List<RealInterval>? {
    if (node.labels.size != node.values.size || node.labels.size > 12 ||
        node.labels.any { it != null && it !is String }) return null
    if (child != null && (child.size !in 2..3 || child.any { it.extent() > profileLimit })) return null
    val leaf = node.children.isEmpty()
    fun args(vararg names: String, extra: Set<String> = emptySet()) =
        geometryArguments(node.labels, node.values, names.toList(), extra)
    val box = when (node.operator) {
        "square" -> {
            if (!leaf) return null
            val a = args("size", "center")
            val center = (a["center"] ?: false) as? Boolean ?: return null
            val size = pair(a.getOrDefault("size", 1)) ?: return null
            if (size.any { it.lower <= 0 }) return null
            size.map { span(it, center) }
        }
        "circle" -> {
            if (!leaf) return null
            val a = idealCircleArguments(node)
            if (a["r"] != null && a["d"] != null) return null
            if (a["d"] == null && a["r"] == null && ("d" in a || "r" in a)) return null
            val r = if (a["d"] != null) (dimension(a["d"]) ?: return null) * halfSize
                    else dimension(a["r"] ?: 1) ?: return null
            if (r.lower <= 0) return null
            List(2) { RealInterval(-r.upper, r.upper) }
        }
        "polygon", "polyhedron" -> {
            if (!leaf) return null
            val planar = node.operator == "polygon"
            val a = if (planar) args("points", "paths", "convexity")
                    else args("points", "faces", "convexity", extra = setOf("triangles"))
            pointEnvelope(a["points"], if (planar) 2 else 3, charge) ?: return null
        }
        "offset" -> {
            if (child == null || child.size != 2) return null
            // Both inward offsets only remove points. An outward round
            // offset is bounded by dilation by a disk. A miter can extend
            // much farther than delta at an acute vertex.
            val a = args("r", extra = fragmentOptions + setOf("delta", "chamfer"))
            if (a.getOrDefault("chamfer", false) !is Boolean) return null
            if ("delta" in a) {
                if ("r" in a) return null
                val delta = dimension(a["delta"]) ?: return null
                if (delta.upper <= 0) child else expandedHull(node, child, delta, charge) ?: return null
            } else {
                val radius = dimension(a["r"]) ?: return null
                if (radius.upper <= 0.0) child
                else child.map { it + RealInterval(-radius.upper, radius.upper) }
            }
        }
        "projection" -> {
            if (child == null || child.size != 3) return null
            args("cut", "convexity")
            child.take(2)
        }
        "linear_extrude" -> {
            if (child == null || child.size != 2) return null
            extrusion(child, linearArgs(node)) ?: return null
        }
        "rotate_extrude" -> {
            if (child == null || child.size != 2) return null
            val a = args("angle", extra = fragmentOptions + "convexity")
            if (a["angle"] != null && dimension(a["angle"]) == null) return null
            // A full revolution encloses every partial sweep on either side of the axis.
            val r = child[0].extent()
            listOf(RealInterval(-r, r), RealInterval(-r, r), child[1])
        }
        else -> return null
    }
    return box.takeIf { it.all { axis -> axis.extent() <= profileLimit } }
}
