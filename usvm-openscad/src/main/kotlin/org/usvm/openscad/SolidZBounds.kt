package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

/** Attained end planes of non-degenerate solids. Restrict accumulated coordinates to 64 units
 * and to eight nested transforms. Float32 conversion at each transform (< 8e-6 per level)
 * and six-significant-digit native export (< 5e-5 here) fit in the 0.0005 end-plane guard. */
private val planeSlack = RealInterval(-0.0005, 0.0005)
private val origin = RealInterval(0.0, 0.0)
private val half = RealInterval(0.5, 0.5)

private fun dimension(value: Any?): RealInterval? =
    intervalBoundsOrNull(value) ?: (value as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { RealInterval(it, it) }

private fun RealInterval.magnitude() = maxOf(abs(lower), abs(upper))

private fun triple(value: Any?): List<RealInterval>? {
    val vector = value as? List<*> ?: return null
    if (vector.size != 3) return null
    return vector.map { dimension(it) ?: return null }
}

private fun endPlanes(node: BoundsNode, z: RealInterval, travel: Double): Pair<RealInterval, RealInterval>? {
    if (node.children.isNotEmpty()) return null
    val args: Map<String, Any?>
    val height: RealInterval
    val extent: Double
    when (node.operator) {
        "cube" -> {
            args = geometryArguments(node.labels, node.values, listOf("size", "center"))
            val size = args.getOrDefault("size", 1)
            val axes = triple(size) ?: dimension(size)?.let { listOf(it, it, it) } ?: return null
            if (axes.any { it.lower < 0.03125 }) return null
            height = axes[2]
            extent = axes.maxOf { it.upper }
        }
        "cylinder" -> {
            args = geometryArguments(node.labels, node.values, listOf("h", "r1", "r2", "center"),
                setOf("r", "d", "d1", "d2", "\$fn", "\$fa", "\$fs"))
            height = dimension(args.getOrDefault("h", 1)) ?: return null
            val facets = (args["\$fn"] as? Number)?.toDouble() ?: return null
            if (height.lower < 0.03125 || facets !in 3.0..256.0 || facets != Math.rint(facets)) return null
            for (name in listOf("\$fa", "\$fs")) {
                if (name in args && (args[name] as? Number)?.toDouble()?.let { it.isFinite() && it >= 0.01 } != true) return null
            }
            val keys = args.keys.intersect(setOf("r", "d", "r1", "r2", "d1", "d2"))
            if (keys !in listOf(emptySet(), setOf("r"), setOf("d"), setOf("r1", "r2"), setOf("d1", "d2"))) return null
            val radii = keys.map { key ->
                val value = dimension(args[key]) ?: return null
                if (key.startsWith("d")) value * half else value
            }.ifEmpty { listOf(RealInterval(1.0, 1.0)) }
            if (radii.any { it.lower <= facets * 0.03125 }) return null
            extent = maxOf(height.upper, radii.maxOf { it.upper })
        }
        else -> return null
    }
    if (extent + travel > 64) return null
    val centered = args.getOrDefault("center", false) as? Boolean ?: return null
    val top = if (centered) height * half else height
    val bottom = if (centered) -top else origin
    return (bottom + z + planeSlack) to (top + z + planeSlack)
}

internal fun solidZBounds(roots: List<BoundsNode>): Pair<RealInterval, RealInterval>? {
    fun bounds(nodes: List<BoundsNode>, z: RealInterval, travel: Double, transforms: Int): Pair<RealInterval, RealInterval>? {
        val parts = nodes.map { node ->
            when (node.operator) {
                "union" -> {
                    if (node.labels.isNotEmpty()) return null
                    bounds(node.children, z, travel, transforms)
                }
                "translate" -> {
                    val args = geometryArguments(node.labels, node.values, listOf("v"))
                    val vector = triple(args["v"]) ?: return null
                    val moved = travel + vector.maxOf { it.magnitude() }
                    if (transforms == 8 || moved > 64) return null
                    bounds(node.children, z + vector[2], moved, transforms + 1)
                }
                else -> endPlanes(node, z, travel)
            } ?: return null
        }.sortedBy { it.first.lower }
        if (parts.isEmpty()) return null
        // Separate components are safe for the native solid validator. Touching or overlapping
        // envelopes need additional information about topology before certifying the union.
        if (parts.zipWithNext().any { (a, b) -> a.second.upper >= b.first.lower }) return null
        return parts.first().first to parts.last().second
    }
    return bounds(roots, origin, 0.0, 0)
}
