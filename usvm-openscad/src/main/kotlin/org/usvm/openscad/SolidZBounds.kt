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

// An entry bounds the attained minimum and maximum along one axis. A missing entry
// carries no certificate for that axis (in particular, the radial axes of a faceted cylinder).
private data class EndPlanes(val low: RealInterval, val high: RealInterval)

private fun endPlanes(node: BoundsNode, position: List<RealInterval>, travel: Double): List<EndPlanes?>? {
    if (node.children.isNotEmpty()) return null
    val args: Map<String, Any?>
    val sizes: List<RealInterval?>
    val extent: Double
    when (node.operator) {
        "cube" -> {
            args = geometryArguments(node.labels, node.values, listOf("size", "center"))
            val size = args.getOrDefault("size", 1)
            val axes = triple(size) ?: dimension(size)?.let { listOf(it, it, it) } ?: return null
            if (axes.any { it.lower < 0.03125 }) return null
            sizes = axes
            extent = axes.maxOf { it.upper }
        }
        "cylinder" -> {
            args = geometryArguments(node.labels, node.values, listOf("h", "r1", "r2", "center"),
                setOf("r", "d", "d1", "d2", "\$fn", "\$fa", "\$fs"))
            val height = dimension(args.getOrDefault("h", 1)) ?: return null
            sizes = listOf(null, null, height)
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
    return sizes.mapIndexed { axis, size ->
        size?.let {
            val high = if (centered) it * half else it
            val low = if (centered) -high else origin
            EndPlanes(low + position[axis] + planeSlack, high + position[axis] + planeSlack)
        }
    }
}

private fun separatedUnion(parts: List<List<EndPlanes?>>): List<EndPlanes?>? {
    if (parts.isEmpty()) return null
    if (parts.size == 1) return parts.single()

    // Prove separation on any one axis before combining extrema on all axes. This
    // also permits measuring the height of a horizontal array. Touching envelope
    // endpoints can correspond to nonmanifold contact and leave the check unresolved.
    val projections = (0..2).map { axis -> parts.mapNotNull { it[axis] } }
    val separated = projections.any { projection ->
        projection.size == parts.size && projection.sortedBy { it.low.lower }
            .zipWithNext().all { (a, b) -> a.high.upper < b.low.lower }
    }
    if (!separated) return null
    return projections.map { extents ->
        if (extents.size != parts.size) null
        else EndPlanes(
            RealInterval(extents.minOf { it.low.lower }, extents.minOf { it.low.upper }),
            RealInterval(extents.maxOf { it.high.lower }, extents.maxOf { it.high.upper })
        )
    }
}

internal fun solidAxisBounds(roots: List<BoundsNode>, axis: Int): Pair<RealInterval, RealInterval>? {
    fun bounds(nodes: List<BoundsNode>, position: List<RealInterval>, travel: Double, transforms: Int): List<EndPlanes?>? {
        val parts = nodes.map { node ->
            when (node.operator) {
                "union" -> {
                    if (node.labels.isNotEmpty()) return null
                    bounds(node.children, position, travel, transforms)
                }
                "translate" -> {
                    val args = geometryArguments(node.labels, node.values, listOf("v"))
                    val vector = triple(args["v"]) ?: return null
                    val moved = travel + vector.maxOf { it.magnitude() }
                    if (transforms == 8 || moved > 64) return null
                    bounds(node.children, position.zip(vector, RealInterval::plus), moved, transforms + 1)
                }
                else -> endPlanes(node, position, travel)
            } ?: return null
        }
        return separatedUnion(parts)
    }
    val extent = bounds(roots, List(3) { origin }, 0.0, 0)?.get(axis) ?: return null
    return extent.low to extent.high
}
