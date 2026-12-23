package org.usvm.openscad

import org.usvm.approximation.RealInterval

private fun identityMatrix(node: BoundsNode): Boolean {
    if (node.labels.size != 1 || node.labels[0] != null && node.labels[0] != "m") return false
    val matrix = node.values.singleOrNull() as? List<*> ?: return false
    return matrix.size == 4 && matrix.indices.all { i ->
        val row = matrix[i] as? List<*> ?: return false
        row.size == 4 && row.indices.all { j ->
            (row[j] as? Number)?.toDouble() == (if (i == j) 1.0 else 0.0)
        }
    }
}

private fun hullCoordinate(v: Any?): RealInterval? {
    val x = intervalBoundsOrNull(v) ?: (v as? Number)?.toDouble()?.takeIf { it.isFinite() }
        ?.let { RealInterval(it, it) } ?: return null
    return x.takeIf { it.lower >= -4096 && it.upper <= 4096 }
}

private class HullCap(val z: Double, val contains: (VolumeAxes) -> Boolean)

private fun hullCap(vertices: List<VolumeAxes>, charge: () -> Unit): HullCap? {
    val z = vertices.first()[2].lower
    if (vertices.any { it[2].lower != z || it[2].upper != z }) return null
    fun side(i: Int, p: VolumeAxes): Int {
        charge()
        val a = vertices[i]
        val b = vertices[(i + 1) % vertices.size]
        val cross = (b[0] - a[0]) * (p[1] - a[1]) - (b[1] - a[1]) * (p[0] - a[0])
        return when {
            cross.lower > 0 -> 1
            cross.upper < 0 -> -1
            else -> 0
        }
    }
    // Check every other vertex, including non-neighbours. Local turns alone
    // would also admit a self-intersecting star.
    val winding = side(0, vertices[2])
    if (winding == 0) return null
    for (i in vertices.indices) for (j in vertices.indices) {
        if (j != i && j != (i + 1) % vertices.size && side(i, vertices[j]) != winding) return null
    }
    return HullCap(z) { p -> vertices.indices.all { side(it, p) == winding } }
}

/** A vertical segment whose XY lies strictly inside both convex caps belongs
 * to their hull. The open polyhedron itself need not enclose any material.
 * Failure of this sufficient condition gives no information about exterior. */
internal fun idealVolumeHull(node: BoundsNode, outer: VolumeAxes?, charge: () -> Unit): VolumePrimitive? {
    if (outer?.size != 3 || node.operator != "hull" || node.labels.isNotEmpty() || node.values.isNotEmpty())
        return null
    var child = node.children.singleOrNull() ?: return null
    while (child.operator != "polyhedron") {
        charge()
        when (child.operator) {
            "union" -> if (child.labels.isNotEmpty() || child.values.isNotEmpty()) return null
            "multmatrix" -> if (!identityMatrix(child)) return null
            else -> return null
        }
        child = child.children.singleOrNull() ?: return null
    }
    if (child.children.isNotEmpty() || child.labels.size !in 2..3 || child.labels.size != child.values.size ||
        child.labels.any { it != null && it !is String }) return null
    val args = try {
        geometryArguments(child.labels, child.values, listOf("points", "faces", "convexity"))
    } catch (_: UnsupportedOperationException) {
        return null
    }
    val points = args["points"] as? List<*> ?: return null
    val faces = args["faces"] as? List<*> ?: return null
    if (points.size !in 6..128 || faces.size != 2) return null
    val used = BooleanArray(points.size)
    val caps = faces.map { face ->
        if (face !is List<*> || face.size !in 3..64) return null
        val vertices = face.map { index ->
            charge()
            val number = (index as? Number)?.toDouble() ?: return null
            val i = number.toInt()
            if (number != i.toDouble() || i !in points.indices || used[i]) return null
            used[i] = true
            val point = points[i] as? List<*> ?: return null
            if (point.size != 3) return null
            point.mapIndexed { axis, v ->
                val x = hullCoordinate(v) ?: return null
                if (x.lower < outer[axis].lower || x.upper > outer[axis].upper) return null
                x
            }
        }
        hullCap(vertices, charge) ?: return null
    }
    val low = minOf(caps[0].z, caps[1].z)
    val high = maxOf(caps[0].z, caps[1].z)
    if (low == high || used.any { !it }) return null
    return VolumePrimitive(outer) { p ->
        charge()
        if (p.size == 3 && p[2].lower > low && p[2].upper < high && caps.all { it.contains(p) })
            BoxRelation.INSIDE else BoxRelation.UNKNOWN
    }
}
