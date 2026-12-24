package org.usvm.openscad

import java.math.BigDecimal

private class StlBounds(points: Collection<StlPoint>) {
    val lo = StlPoint(points.minOf { it.x }, points.minOf { it.y }, points.minOf { it.z })
    val hi = StlPoint(points.maxOf { it.x }, points.maxOf { it.y }, points.maxOf { it.z })

    fun separate(b: StlBounds): Boolean =
        hi.x < b.lo.x || b.hi.x < lo.x || hi.y < b.lo.y || b.hi.y < lo.y || hi.z < b.lo.z || b.hi.z < lo.z
}

// An oriented face (a,b,c) adds the arc b -> c to the link of a.
// A single cycle visits every neighbor exactly once. This implies that
// each incident edge has two opposite uses and excludes pinched vertices.
private fun singleFan(link: Map<StlPoint, StlPoint>): Boolean {
    if (link.size < 3) return false
    val start = link.keys.first()
    var point = start
    repeat(link.size) { i ->
        point = link[point] ?: return false
        if (point == start) return i == link.size - 1
    }
    return false
}

// The binary decoder supplies finite vertices with signed zeros normalized.
// Admit separate solids, but make no inference about nested shells or
// winding rules when the bounding boxes of two components overlap.
internal fun validStlShell(
    faces: List<List<StlPoint>>, checkIntersections: Boolean = true, charge: () -> Unit,
): Boolean {
    if (faces.size < 4) return false
    val links = linkedMapOf<StlPoint, MutableMap<StlPoint, StlPoint>>()
    for (face in faces) {
        charge()
        if (face.size != 3) return false
        for (i in face.indices) {
            val link = links.getOrPut(face[i]) { hashMapOf() }
            if (link.put(face[(i + 1) % 3], face[(i + 2) % 3]) != null) return false
        }
    }

    val outgoing = faces.groupBy { it.first() }
    val visited = hashSetOf<StlPoint>()
    val bounds = mutableListOf<StlBounds>()
    for (start in links.keys) {
        if (!visited.add(start)) continue
        val pending = ArrayDeque<StlPoint>()
        pending.add(start)
        val index = linkedMapOf<StlPoint, Int>()
        while (pending.isNotEmpty()) {
            charge()
            val point = pending.removeFirst()
            index[point] = index.size
            val link = links.getValue(point)
            if (!singleFan(link)) return false
            for (neighbor in link.keys) if (visited.add(neighbor)) pending.add(neighbor)
        }
        val box = StlBounds(index.keys)
        for (other in bounds) {
            charge()
            if (!box.separate(other)) return false
        }
        bounds.add(box)

        // BigDecimal(Double) preserves the exact dyadic coordinates. In
        // particular, close binary32 vertices must not collapse to CSG6.
        val points = index.keys.map { listOf(BigDecimal(it.x), BigDecimal(it.y), BigDecimal(it.z)) }
        val triangles = index.keys.flatMap { outgoing[it].orEmpty() }.map { face -> face.map(index::getValue) }
        if (!simpleOutwardTriangles(points, triangles, checkIntersections, charge)) return false
    }
    return true
}
