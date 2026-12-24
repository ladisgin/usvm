package org.usvm.openscad

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode

private val csgPrecision = MathContext(6, RoundingMode.HALF_UP)

internal fun csgCoordinate(number: Number): BigDecimal =
    BigDecimal(number.toDouble(), csgPrecision).stripTrailingZeros()

// The replay reads CSG coordinates back as binary64. Express those binary fractions
// on a common integer lattice, without rounding any orientation determinant.
private data class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger) {
    operator fun minus(b: Point) = Point(x - b.x, y - b.y, z - b.z)
    fun cross(b: Point) = Point(y * b.z - z * b.y, z * b.x - x * b.z, x * b.y - y * b.x)
    fun dot(b: Point) = x * b.x + y * b.y + z * b.z
    fun at(axis: Int) = when (axis) { 0 -> x; 1 -> y; else -> z }
    fun zero() = x.signum() == 0 && y.signum() == 0 && z.signum() == 0
}

private class Triangle(val points: List<Point>) {
    val normal = (points[1] - points[0]).cross(points[2] - points[0])
    val min = List(3) { axis -> points.minOf { it.at(axis) } }
    val max = List(3) { axis -> points.maxOf { it.at(axis) } }

    private fun hits(a: Point, b: Point): Boolean {
        val first = normal.dot(a - points[0]).signum()
        val last = normal.dot(b - points[0]).signum()
        if (first * last > 0) return false
        val line = b - a
        if (first == 0 && last == 0) {
            // Coplanar separating axes are perpendicular to the segment or a triangle edge.
            val axis = normal.cross(line)
            val side = points.map { axis.dot(it - a).signum() }
            if (side.all { it > 0 } || side.all { it < 0 }) return false
            return points.indices.all { i ->
                val start = points[i]
                val inward = normal.cross(points[(i + 1) % 3] - start)
                inward.dot(a - start).signum() >= 0 || inward.dot(b - start).signum() >= 0
            }
        }
        // The line meets the triangle plane in the segment. Oriented volumes
        // against its three edges give the barycentric signs at that point.
        var sign = 0
        for (i in points.indices) {
            val side = line.dot((points[i] - a).cross(points[(i + 1) % 3] - a)).signum()
            if (side * sign < 0) return false
            if (side != 0) sign = side
        }
        return true
    }

    private fun hitsOtherEdge(other: Triangle, shared: Point?): Boolean =
        other.points.indices.any { i ->
            val a = other.points[i]
            val b = other.points[(i + 1) % 3]
            a != shared && b != shared && hits(a, b)
        }

    fun overlaps(other: Triangle): Boolean {
        val shared = points.filter { it in other.points }
        return when (shared.size) {
            3 -> true
            2 -> {
                // Noncoplanar adjacent faces meet only along the shared edge.
                val (a, b) = shared
                val c = other.points.first { it !in shared }
                normal.dot(c - a).signum() == 0 &&
                    (b - a).cross(c - a).dot((b - a).cross(points.first { it !in shared } - a)).signum() > 0
            }
            else -> {
                // With a common vertex any larger intersection extends to an
                // opposite edge of at least one triangle (possibly at an endpoint).
                val vertex = shared.singleOrNull()
                hitsOtherEdge(other, vertex) || other.hitsOtherEdge(this, vertex)
            }
        }
    }
}

private fun integerVertices(raw: List<List<Number>>): List<Point> {
    val coordinates = raw.map { row -> row.map {
        val printed = csgCoordinate(it).toDouble()
        if (!printed.isFinite()) unsupportedGeometry("CSG coordinate overflow")
        BigDecimal(printed)
    } }
    return integerLattice(coordinates)
}

private fun integerLattice(coordinates: List<List<BigDecimal>>): List<Point> {
    val scale = coordinates.maxOf { row -> row.maxOf { it.scale() } }
    return coordinates.map { row ->
        val (x, y, z) = row.map { it.setScale(scale).unscaledValue() }
        Point(x, y, z)
    }
}

// The caller validates sizes and indices before any face can refute the query.
// Collinear points (including coincident positions) lie in a common plane.
internal fun planarFaces(raw: List<List<Number>>, faces: List<List<Int>>): Boolean {
    val vertices = integerVertices(raw)
    for (face in faces) {
        val origin = vertices[face.first()]
        var direction: Point? = null
        var normal: Point? = null
        for (i in 1 until face.size) {
            val offset = vertices[face[i]] - origin
            when {
                normal != null -> if (normal.dot(offset).signum() != 0) return false
                direction != null -> normal = direction.cross(offset).takeUnless { it.zero() }
                !offset.zero() -> direction = offset
            }
        }
    }
    return true
}

private fun nondegenerateTriangles(vertices: List<Point>, faces: List<List<Int>>): List<Triangle>? {
    return faces.map { face ->
        Triangle(face.map { vertices[it] }).also { if (it.normal.zero()) return null }
    }
}

internal fun simpleTriangles(raw: List<List<Number>>, faces: List<List<Int>>, budget: Int): Boolean {
    if (faces.isEmpty() || faces.any { it.size != 3 })
        unsupportedGeometry("Expected a nonempty triangle mesh")
    if (raw.size > budget || faces.size > budget) throw DiagramBudgetExceeded("Mesh size budget exceeded")
    val triangles = nondegenerateTriangles(integerVertices(raw), faces) ?: return false
    var comparisons = 0L
    var exactTests = 0
    return simpleSweep(triangles,
        { if (++comparisons > 64L * budget) throw DiagramBudgetExceeded("Triangle sweep budget exceeded") },
        { if (++exactTests > budget) throw DiagramBudgetExceeded("Triangle pair budget exceeded") })
}

// One closed, consistently oriented component. Input coordinates already
// represent the binary vertices exactly, without CSG printing or rounding.
internal fun simpleOutwardTriangles(
    coordinates: List<List<BigDecimal>>, faces: List<List<Int>>, checkIntersections: Boolean, charge: () -> Unit,
): Boolean {
    val triangles = nondegenerateTriangles(integerLattice(coordinates), faces) ?: return false
    // Six times the signed volume in lattice units.
    if (triangles.sumOf { it.normal.dot(it.points[0]) }.signum() <= 0) return false
    if (!checkIntersections) return true
    var comparisons = 0L
    return simpleSweep(triangles, { if (comparisons++ % 16 == 0L) charge() }, charge)
}

private inline fun simpleSweep(triangles: List<Triangle>, compare: () -> Unit, exact: () -> Unit): Boolean {
    val axis = (0..2).maxBy { i -> triangles.maxOf { it.max[i] } - triangles.minOf { it.min[i] } }
    val sorted = triangles.sortedBy { it.min[axis] }
    for ((i, a) in sorted.withIndex()) {
        for (j in i + 1 until sorted.size) {
            val b = sorted[j]
            if (a.max[axis] < b.min[axis]) break
            compare()
            if ((0..2).any { a.max[it] < b.min[it] || b.max[it] < a.min[it] }) continue
            exact()
            if (a.overlaps(b)) return false
        }
    }
    return true
}
