package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

private val fragmentKeys = setOf("\$fn", "\$fa", "\$fs")
private val extrusionKeys = fragmentKeys + setOf("center", "convexity", "twist", "scale", "slices")
private const val minimumSize = 1.0 / 32.0
private const val profileLimit = 128.0

private fun BoundsNode.arguments(positional: List<String>, extra: Set<String> = emptySet()): Map<String, Any?>? {
    if (labels.size != values.size || labels.any { it != null && it !is String }) return null
    return try {
        geometryArguments(labels, values, positional, extra)
    } catch (_: UnsupportedOperationException) {
        null
    }
}

private fun span(value: Any?): RealInterval? = intervalBoundsOrNull(value)
    ?: (value as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { RealInterval(it, it) }

private fun bounded(value: Any?, low: Double, high: Double) =
    span(value)?.let { it.lower >= low && it.upper <= high } == true

private fun integer(value: Any?, low: Int, high: Int): Int? {
    val n = span(value) ?: return null
    return n.lower.toInt().takeIf { it in low..high && n.lower == it.toDouble() && n.upper == n.lower }
}

private fun validFragments(args: Map<String, Any?>): Boolean {
    val fn = integer(args.getOrDefault("\$fn", 0), 0, 256) ?: return false
    return (fn == 0 || fn >= 3) && bounded(args.getOrDefault("\$fa", 12), 0.01, 360.0) &&
        bounded(args.getOrDefault("\$fs", 2), 0.01, 4096.0)
}

private fun validBox(node: BoundsNode, dimensions: Int): Boolean {
    if (node.children.isNotEmpty()) return false
    val args = node.arguments(listOf("size", "center")) ?: return false
    if (args.getOrDefault("center", false) !is Boolean) return false
    val size = args.getOrDefault("size", 1)
    return if (size is List<*>) size.size == dimensions && size.all { bounded(it, minimumSize, profileLimit) }
           else bounded(size, minimumSize, profileLimit)
}

private fun validPolygon(points: Any?): Boolean {
    if (points !is List<*> || points.size !in 3..64) return false
    val vertices = points.map { point ->
        if (point !is List<*> || point.size != 2 || !point.all { bounded(it, -profileLimit, profileLimit) })
            return false
        point.map { span(it) ?: return false }
    }
    // Every other vertex must lie strictly on the same side of every edge.
    // Testing only consecutive triples would admit a self-intersecting star.
    var winding = 0
    for ((i, a) in vertices.withIndex()) {
        val j = (i + 1) % vertices.size
        val b = vertices[j]
        val dx = b[0] - a[0]
        val dy = b[1] - a[1]
        val length = maxOf(abs(dx.lower), abs(dx.upper)) + maxOf(abs(dy.lower), abs(dy.upper))
        val guard = minimumSize * length
        for ((k, c) in vertices.withIndex()) {
            if (k == i || k == j) continue
            val area = dx * (c[1] - a[1]) - dy * (c[0] - a[0])
            val side = when {
                area.lower > guard -> 1
                area.upper < -guard -> -1
                else -> return false
            }
            if (winding != 0 && side != winding) return false
            winding = side
        }
    }
    return true
}

// Do not mask a bad profile or a failed asset load just because Z separates.
// This whitelist only establishes the input shape. It never infers XY coverage.
private fun validSection(node: BoundsNode): Boolean {
    if (node.operator == "projection") {
        val args = node.arguments(listOf("cut")) ?: return false
        val child = node.children.singleOrNull() ?: return false
        return args.getOrDefault("cut", false) == false && child.operator == "cube" && validBox(child, 3)
    }
    if (node.operator == "offset") {
        val args = node.arguments(listOf("r"), fragmentKeys + "delta") ?: return false
        val child = node.children.singleOrNull() ?: return false
        return !("delta" in args && "r" in args) && validFragments(args) &&
            bounded(args.getOrDefault("delta", args.getOrDefault("r", 1)), 0.0, profileLimit) &&
            child.operator == "square" && validBox(child, 2)
    }
    if (node.children.isNotEmpty()) return false
    return when (node.operator) {
        "square" -> validBox(node, 2)
        "circle" -> {
            val args = node.arguments(listOf("r"), fragmentKeys + "d") ?: return false
            if (!validFragments(args) || "r" in args && "d" in args) return false
            if ("d" in args) bounded(args["d"], 2 * minimumSize, 2 * profileLimit)
            else bounded(args.getOrDefault("r", 1), minimumSize, profileLimit)
        }
        "polygon" -> {
            val args = node.arguments(listOf("points")) ?: return false
            validPolygon(args["points"])
        }
        "text" -> {
            val args = node.arguments(listOf("text", "size"), fragmentKeys) ?: return false
            val text = args["text"] as? String ?: return false
            validFragments(args) && text.length in 1..16 && text.all { it in '!'..'~' } &&
                bounded(args.getOrDefault("size", 10), 1.0, 32.0)
        }
        else -> false
    }
}

/**
 * A vertical linear extrusion puts each ring at z = (i / slices - center / 2) * height.
 * Twist and taper act only in XY. The Z interval also contains the faces joining the rings.
 * A false result means no proof, even for a box fully contained in the height interval.
 */
internal fun outsideExtrusion(node: BoundsNode, box: GeometryBox): Boolean {
    if (node.operator != "linear_extrude" || box.axes.size != 3) return false
    // Only height is unambiguously positional across the supported profiles.
    // In particular, reject the 2026 direction vector v and the legacy file form.
    val args = node.arguments(listOf("height"), extrusionKeys) ?: return false
    val height = span(args.getOrDefault("height", 100)) ?: return false
    if (height.lower <= minimumSize || box.translationMagnitude !in 0.0..4096.0 ||
        height.upper + box.translationMagnitude > 4096.0) return false
    val centered = args.getOrDefault("center", false) as? Boolean ?: return false
    val hi = if (centered) height * RealInterval(0.5, 0.5) else height
    val lo = if (centered) -hi else RealInterval(0.0, 0.0)
    if (slab(box.axes[2], lo, hi) != BoxRelation.OUTSIDE) return false

    if (!validFragments(args) || integer(args.getOrDefault("convexity", 1), 1, 256) == null) return false
    val slices = integer(args.getOrDefault("slices", 1), 1, 256) ?: return false
    if (height.lower / slices <= minimumSize) return false
    val turn = 45.0 * slices
    if (!bounded(args.getOrDefault("twist", 0), -turn, turn)) return false
    val scale = args.getOrDefault("scale", 1)
    if (scale is List<*>) {
        if (scale.size != 2 || !scale.all { bounded(it, 0.25, 4.0) }) return false
    } else if (!bounded(scale, 0.25, 4.0)) return false
    return validSection(node.children.singleOrNull() ?: return false)
}
