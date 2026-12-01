package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

/** A completely evaluated geometry whose enclosing box misses a requested end plane.
 * Only the root postcondition may present this as a candidate for source replay. */
internal object OuterBoundsMiss

private typealias Box = List<RealInterval>
private val zeroCoordinate = RealInterval(0.0, 0.0)
// At coordinates <= 64, this covers two planar Clipper cells (2^-16), conversion
// to float32, snapping to the 3D grid (2^-20), and six-significant-digit export.
// Charge it at each geometric operation; interval arithmetic rounds outwards.
private val coordinateError = RealInterval(-0.0005, 0.0005)

private fun coordinate(value: Any?): Double? =
    (value as? Number)?.toDouble()?.takeIf { abs(it) <= 64 }

private fun boxOf(parts: List<Box>): Box? {
    val dim = parts.firstOrNull()?.size ?: return null
    if (parts.any { it.size != dim }) return null
    return List(dim) { i -> RealInterval(parts.minOf { it[i].lower }, parts.maxOf { it[i].upper }) }
}

private fun enclosingBox(node: BoundsNode): Box? {
    fun args(vararg positional: String, extra: Set<String> = emptySet()) =
        geometryArguments(node.labels, node.values, positional.toList(), extra)
    val children = node.children.map { enclosingBox(it) ?: return null }.filter { it.isNotEmpty() }
    val box = when (node.operator) {
        "cube", "square" -> {
            if (children.isNotEmpty()) return null
            val dim = if (node.operator == "cube") 3 else 2
            val a = args("size", "center")
            val size = a.getOrDefault("size", 1)
            val coords = size as? List<*> ?: List(dim) { size }
            val center = a.getOrDefault("center", false) as? Boolean ?: return null
            if (coords.size != dim) return null
            coords.map { value ->
                val length = coordinate(value)?.takeIf { it > 0 } ?: return null
                if (center) RealInterval(-length / 2, length / 2) else RealInterval(0.0, length)
            }
        }
        "polygon" -> {
            if (children.isNotEmpty()) return null
            val a = args("points", "paths", "convexity")
            if (a["paths"] != null) return null
            val points = a["points"] as? List<*> ?: return null
            if (points.size !in 3..1024) return null
            val vertices = points.map { point ->
                val xy = point as? List<*> ?: return null
                if (xy.size != 2) return null
                xy.map { v -> coordinate(v)?.let { RealInterval(it, it) } ?: return null }
            }
            boxOf(vertices) ?: return null
        }
        "translate" -> {
            val child = children.singleOrNull() ?: return null
            val vector = args("v")["v"] as? List<*> ?: return null
            if (vector.size !in child.size..3) return null
            val offsets = vector.map { coordinate(it) ?: return null }
            child.mapIndexed { i, span -> span + RealInterval(offsets[i], offsets[i]) }
        }
        "multmatrix" -> {
            val child = children.singleOrNull() ?: return null
            val matrix = args("m")["m"] as? List<*> ?: return null
            val rows = matrix.map { row ->
                (row as? List<*>)?.map { coordinate(it) ?: return null } ?: return null
            }
            if (rows.size != 4 || rows.any { it.size != 4 } || rows.last() != listOf(0.0, 0.0, 0.0, 1.0))
                return null
            // Axis reflections and translations cover the target transforms exactly.
            if ((0..2).any { i -> abs(rows[i][i]) != 1.0 || (0..2).any { j -> i != j && rows[i][j] != 0.0 } })
                return null
            child.mapIndexed { i, span ->
                val offset = rows[i][3]
                (if (rows[i][i] > 0) span else -span) + RealInterval(offset, offset)
            }
        }
        "rotate_extrude" -> {
            val profile = children.singleOrNull()?.takeIf { it.size == 2 } ?: return null
            if (node.labels.any { it == null }) return null
            val a = args("angle", "convexity", extra = setOf("\$fn", "\$fs", "\$fa"))
            if ((a.getOrDefault("angle", 360) as? Number)?.toDouble() != 360.0) return null
            val facets = (a["\$fn"] as? Number)?.toDouble() ?: return null
            if (facets !in 3.0..256.0 || facets != Math.rint(facets)) return null
            if (listOf("\$fa", "\$fs").any { it in a && coordinate(a[it])?.let { n -> n >= 0.01 } != true }) return null
            val radius = maxOf(abs(profile[0].lower), abs(profile[0].upper))
            listOf(RealInterval(-radius, radius), RealInterval(-radius, radius), profile[1])
        }
        "union", "difference", "hull" -> {
            if (node.labels.isNotEmpty()) return null
            // The envelope of all inputs also bounds every scanline of the planar
            // clipper. This deliberately includes the mask even in a difference.
            if (children.isEmpty()) return emptyList()
            boxOf(children) ?: return null
        }
        "minkowski" -> {
            args("convexity")
            if (children.isEmpty() || children.any { it.size != 3 }) return null
            // OpenSCAD 2021.01 drops empty children. Include zero as a possible
            // summand in every coordinate, even when the operand is translated.
            List(3) { i -> children.fold(zeroCoordinate) { sum, part ->
                sum + RealInterval(minOf(0.0, part[i].lower), maxOf(0.0, part[i].upper))
            } }
        }
        else -> return null
    }
    if (box.any { it.lower < -64 || it.upper > 64 }) return null
    return box.map { it + coordinateError }
}

internal fun outsideZEnvelope(roots: List<BoundsNode>, check: IntervalGeometryCheck.AxisBounds): Boolean {
    if (check.axis != 2) return false
    val box = try {
        boxOf(roots.map { enclosingBox(it) ?: return false })
    } catch (_: UnsupportedOperationException) {
        null
    }
    val z = box?.takeIf { it.size == 3 }?.get(2) ?: return false
    return listOfNotNull(check.min, check.max).any { target ->
        target < z.lower && z.lower - target > check.tolerance ||
            target > z.upper && target - z.upper > check.tolerance
    }
}
