package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

private data class Box3(
    val axes: List<RealInterval>,
    val round: List<Boolean> = listOf(false, false, false),
) : List<RealInterval> by axes

// Work within 64 units and eight translations or signed axis permutations.
// Even eight float32 conversions (each below 8e-6), grid snapping and the
// six-digit Nef export fit inside the end-plane guard. Leave a larger gap
// to cutter boxes and to the other four edges when witnessing a face.
private const val planeGuard = 0.002
private const val gap = 0.02

private fun scalar(value: Any?): Double? = (value as? Number)?.toDouble()?.takeIf { abs(it) <= 64.0 }

private fun vector(value: Any?): List<Double>? {
    val xyz = value as? List<*> ?: return null
    if (xyz.size != 3) return null
    return xyz.map { scalar(it) ?: return null }
}

private fun envelope(parts: List<Box3>) = Box3(List(3) { i ->
    RealInterval(parts.minOf { it[i].lower }, parts.maxOf { it[i].upper })
}, List(3) { i -> parts.any { it.round[i] } })

private enum class Operand { BODY, CUTTER, CUTTER_PART }

// A union (including the union of several cutters) may leave an edge or
// vertex shared by otherwise separated solids. Check the operands before
// discarding the inside of a hollow cutter as well.
private fun possibleContact(parts: List<Box3>): Boolean {
    if (parts.size > 64) return true
    for (i in parts.indices) for (j in 0 until i) {
        val overlap = parts[i].zip(parts[j]) { a, b ->
            minOf(a.upper, b.upper) - maxOf(a.lower, b.lower)
        }
        if (overlap.any { it < -gap }) continue
        if (overlap.count { it < gap } >= 2 || overlap.indices.any { axis ->
                overlap[axis] < gap && (parts[i].round[axis] || parts[j].round[axis])
            }) return true
    }
    return false
}

// For a union or convex hull of boxes, the original boxes remain inside
// and their envelope bounds the result. For a cutter only an outer cover is
// needed: merge hull operands, keep the first operand of a difference.
private class BoxCollector(private val compact: Boolean = false) {
    private var remaining = 512

    fun boxes(node: BoundsNode, role: Operand, moves: Int = 0, depth: Int = 1): List<Box3>? {
        if (--remaining < 0 || moves > 8 || depth > 24) return null
        fun args(vararg names: String) = geometryArguments(node.labels, node.values, names.toList())
        val result = when (node.operator) {
            "cube" -> {
                if (node.children.isNotEmpty()) return null
                val a = args("size", "center")
                val size = a.getOrDefault("size", 1)
                val axes = vector(size) ?: scalar(size)?.let { listOf(it, it, it) } ?: return null
                val center = a.getOrDefault("center", false) as? Boolean ?: return null
                listOf(Box3(axes.map { v ->
                    if (v < 0.1) return null
                    if (center) RealInterval(-v / 2, v / 2) else RealInterval(0.0, v)
                }))
            }
            "cylinder" -> {
                if (role == Operand.BODY || node.children.isNotEmpty()) return null
                listOf(Box3(cylinderEnvelope(node.labels, node.values, compact), listOf(true, true, false)))
            }
            "translate", "rotate", "scale" -> {
                val parts = node.children.flatMap { boxes(it, role, moves + 1, depth + 1) ?: return null }
                when (node.operator) {
                    "rotate" -> {
                        val angle = node.values.singleOrNull() ?: return null
                        if (angle is List<*> && angle.size != 3) return null
                        val turns = QuarterTurns.parse(node.labels, node.values) ?: return null
                        parts.map { part ->
                            Box3(turns.apply(part, inverse = false) { -it },
                                turns.apply(part.round, inverse = false) { it })
                        }
                    }
                    "scale" -> {
                        val scale = vector(args("v")["v"]) ?: return null
                        if (scale.any { abs(it) != 1.0 }) return null
                        parts.map { part -> part.copy(axes = part.mapIndexed { i, axis ->
                            if (scale[i] < 0) -axis else axis
                        }) }
                    }
                    else -> {
                        val shift = vector(args("v")["v"])?.map { RealInterval(it, it) } ?: return null
                        parts.map { part -> part.copy(axes = part.mapIndexed { i, axis -> axis + shift[i] }) }
                    }
                }
            }
            "union", "hull" -> {
                if (node.labels.isNotEmpty()) return null
                val parts = node.children.flatMap { boxes(it, role, moves, depth + 1) ?: return null }
                if (node.operator == "hull") {
                    if (parts.size !in 2..16) return null
                    if (role == Operand.BODY) parts else listOf(envelope(parts))
                } else parts
            }
            "difference" -> {
                if (role != Operand.CUTTER || node.labels.isNotEmpty() || node.children.size < 2) return null
                // Validate even the subtracted operands. Forbid further differences
                // and empty cutters to avoid ambiguity about the first solid.
                val groups = node.children.map { boxes(it, Operand.CUTTER_PART, moves, depth + 1) ?: return null }
                if (possibleContact(groups.flatten())) return null
                groups.first()
            }
            else -> return null
        }
        // A translation of an absent optional child contributes nothing to a
        // positive union or hull. No other empty operand enters this proof.
        if (result.isEmpty() && !(role == Operand.BODY && node.operator == "translate" &&
                node.children.isEmpty())) return null
        if (result.any { part -> part.any { it.lower < -64 || it.upper > 64 } }) return null
        return result
    }
}

private fun Box3.survives(axis: Int, face: Double, cuts: List<Box3>): Boolean {
    fun samples(i: Int): List<Double> {
        val extent = this[i]
        return listOf((extent.lower + extent.upper) / 2, extent.lower + gap, extent.upper - gap)
    }
    val j = (axis + 1) % 3
    val k = (axis + 2) % 3
    fun clear(x: Double, extent: RealInterval) = x < extent.lower - gap || x > extent.upper + gap
    return samples(j).any { y ->
        samples(k).any { z ->
            cuts.all { clear(face, it[axis]) || clear(y, it[j]) || clear(z, it[k]) }
        }
    }
}

private fun Box3.tangentTo(body: Box3): Boolean =
    indices.all { i -> minOf(this[i].upper, body[i].upper) - maxOf(this[i].lower, body[i].lower) > planeGuard } &&
        indices.any { i -> round[i] && (abs(this[i].lower - body[i].lower) <= planeGuard ||
            abs(this[i].upper - body[i].upper) <= planeGuard) }

// Also reject tangent holes when testing the clearance of a probe inside
// a cut. Only the spatial classifier may establish the probe relation.
internal fun possibleBoreContact(node: BoundsNode): Boolean {
    if (node.operator == "difference" && node.children.size >= 2) {
        val collector = BoxCollector(compact = true)
        val body = collector.boxes(node.children.first(), Operand.BODY)
        if (!body.isNullOrEmpty()) {
            val cuts = node.children.drop(1).flatMap { collector.boxes(it, Operand.CUTTER) ?: return true }
            if (possibleContact(cuts) || cuts.any { cut -> body.any(cut::tangentTo) }) return true
        }
    }
    return node.children.any(::possibleBoreContact)
}

/** Finite CGAL only. Never infer attainment from an outer bound alone.
 * If neither end has a surviving patch, defer that axis to the normal fallback.
 * An unproved opposite end retains the full interval of the uncut body. */
internal fun retainedCubeFaces(roots: List<BoundsNode>): List<Pair<RealInterval, RealInterval>?>? {
    var root = roots.singleOrNull() ?: return null
    while (root.operator == "union" && root.labels.isEmpty()) root = root.children.singleOrNull() ?: return null
    if (root.operator != "difference" || root.labels.isNotEmpty() || root.children.size < 2) return null
    val collector = BoxCollector()
    val body = collector.boxes(root.children.first(), Operand.BODY) ?: return null
    val cuts = root.children.drop(1).flatMap { collector.boxes(it, Operand.CUTTER) ?: return null }
    if (body.isEmpty() || body.size * cuts.size > 2048 || possibleContact(body) || possibleContact(cuts)) return null
    val full = envelope(body)
    // A bore tangent to a side may open the boundary along a single edge.
    if (cuts.any { cut -> body.any(cut::tangentTo) }) return null
    return full.mapIndexed { axis, extent ->
        val min = extent.lower
        val max = extent.upper
        val low = body.any { it[axis].lower == min && it.survives(axis, min, cuts) }
        val high = body.any { it[axis].upper == max && it.survives(axis, max, cuts) }
        if (!low && !high) null else {
            RealInterval(min - planeGuard, (if (low) min else max) + planeGuard) to
                RealInterval((if (high) max else min) - planeGuard, max + planeGuard)
        }
    }
}
