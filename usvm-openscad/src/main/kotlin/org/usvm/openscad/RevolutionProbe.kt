package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

// Work in the same local coordinates as classifyGeometry. Keep the solids small
// relative to the transform budget. Over this range 1/32 exceeds the Clipper
// grid, vertex snapping and float32 conversion even after a 4x contraction.
private const val margin = 1.0 / 32
private const val limit = 512.0
private val fragmentNames = setOf("\$fn", "\$fa", "\$fs")

private fun dimension(value: Any?): RealInterval? {
    val x = intervalBoundsOrNull(value) ?: (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
        ?.let { RealInterval(it, it) } ?: return null
    return x.takeIf { it.lower >= -limit && it.upper <= limit }
}

private fun BoundsNode.arguments(positional: List<String>, extra: Set<String> = emptySet()): Map<String, Any?>? {
    if (labels.size != values.size || labels.any { it != null && it !is String }) return null
    return try {
        geometryArguments(labels, values, positional, extra)
    } catch (_: UnsupportedOperationException) {
        null
    }
}

private fun facetLimit(args: Map<String, Any?>): Double? {
    for (name in listOf("\$fa", "\$fs")) {
        if (name in args && (dimension(args[name])?.lower ?: 0.0) < 0.01) return null
    }
    val fn = dimension(args["\$fn"]) ?: return null
    if (fn.lower < 3 || fn.upper > 256) return null
    // Both truncation and upward rounding are safe for the envelope.
    return kotlin.math.ceil(fn.upper)
}

private data class RadialEnvelope(val radius: Double, val bottom: Double, val top: Double)

private fun cylinderEnvelope(node: BoundsNode): RadialEnvelope? {
    if (node.children.isNotEmpty()) return null
    val args = node.arguments(listOf("h", "r1", "r2", "center"), fragmentNames + "r") ?: return null
    val facets = facetLimit(args) ?: return null
    val height = dimension(args.getOrDefault("h", 1)) ?: return null
    val center = args.getOrDefault("center", false) as? Boolean ?: return null
    if (height.lower <= margin) return null
    val radii = when {
        "r" in args && "r1" !in args && "r2" !in args -> listOf(dimension(args["r"]) ?: return null)
        "r" !in args && "r1" in args && "r2" in args ->
            listOf(dimension(args["r1"]) ?: return null, dimension(args["r2"]) ?: return null)
        else -> return null
    }
    // A fixed zero is a single apex. Reject rings that can collapse anywhere
    // in the parameter box and retain the cylinder facet guard on other rings.
    val rings = radii.filterNot { it.lower == 0.0 && it.upper == 0.0 }
    if (rings.isEmpty() || rings.any { it.lower <= margin * facets }) return null
    val r = rings.maxOf { it.upper }
    return if (center) RadialEnvelope(r, -height.upper / 2, height.upper / 2)
        else RadialEnvelope(r, 0.0, height.upper)
}

private fun revolutionEnvelope(node: BoundsNode): RadialEnvelope? {
    // Positional slots differ across dialects. Only a named angle is common.
    val args = node.arguments(emptyList(), fragmentNames + "angle") ?: return null
    val facets = facetLimit(args) ?: return null
    val angle = dimension(args.getOrDefault("angle", 360)) ?: return null
    if (angle.lower < 1 || angle.upper > 360) return null
    val translation = node.children.singleOrNull()?.takeIf { it.operator == "translate" } ?: return null
    val offset = translation.arguments(listOf("v"))?.get("v") as? List<*> ?: return null
    if (offset.size != 2) return null
    val x = dimension(offset[0]) ?: return null
    val z = dimension(offset[1]) ?: return null
    val square = translation.children.singleOrNull()?.takeIf { it.operator == "square" && it.children.isEmpty() }
        ?: return null
    val parameters = square.arguments(listOf("size", "center")) ?: return null
    val center = parameters.getOrDefault("center", false) as? Boolean ?: return null
    val size = parameters.getOrDefault("size", 1)
    val sides = if (size is List<*>) size else listOf(size, size)
    if (sides.size != 2) return null
    val width = dimension(sides[0]) ?: return null
    val height = dimension(sides[1]) ?: return null
    if (width.lower <= margin || height.lower <= margin) return null
    fun extent(s: RealInterval) = if (center) RealInterval(-s.upper / 2, s.upper / 2) else RealInterval(0.0, s.upper)
    val radial = x + extent(width)
    val vertical = z + extent(height)
    if (radial.lower <= margin * facets || radial.upper > limit ||
        vertical.lower < -limit || vertical.upper > limit) return null
    return RadialEnvelope(radial.upper, vertical.lower, vertical.upper)
}

/** Every vertex lies in the full sweep's outer square and height slab.
 * The box is convex, so this includes chords, angular caps and all possible
 * facet counts. Overlap gives no information about occupancy or a central hole. */
internal fun outsideRevolution(node: BoundsNode, box: GeometryBox): Boolean {
    if (box.axes.size != 3 || box.translationMagnitude !in 0.0..4096.0 ||
        box.distortion !in 1.0..4.000001 || box.axes.any { abs(it.lower) > 4096 || abs(it.upper) > 4096 }) return false
    val envelope = when (node.operator) {
        "cylinder" -> cylinderEnvelope(node)
        "rotate_extrude" -> revolutionEnvelope(node)
        else -> null
    } ?: return false
    val z = box.axes[2]
    if (z.lower > envelope.top + margin || z.upper < envelope.bottom - margin) return true
    return box.axes.take(2).any { it.lower > envelope.radius + margin || it.upper < -envelope.radius - margin }
}
