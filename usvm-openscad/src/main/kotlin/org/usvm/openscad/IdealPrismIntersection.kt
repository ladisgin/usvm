package org.usvm.openscad

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.usvm.approximation.RealInterval

private fun reject(reason: String): Nothing = unsupportedGeometry("Ideal prism intersection: $reason")
private val facts = OrderFacts()

// Use outward interval arithmetic even for operations on two constants. In
// particular dx and dy of an edge are real differences of the supplied doubles.
// Keep the affine forms to cancel common travel along an almost tangent flank.
private class FanCoordinate(val bounds: RealInterval, val affine: AffineValue? = null) {
    companion object {
        fun of(value: Any?): FanCoordinate {
            val form = AffineValue.of(value)
            val range = form?.bounds ?: intervalBoundsOrNull(value) ?: reject("expected a numeric coordinate")
            if (range.lower < -4096.0 || range.upper > 4096.0) reject("coordinate out of range")
            return FanCoordinate(range, form)
        }
    }

    private fun combine(op: String, rhs: FanCoordinate, range: RealInterval): FanCoordinate {
        val line = if (affine == null || rhs.affine == null) null
            else affine.linear(op, rhs.affine, range, facts) as? AffineValue
        return FanCoordinate(line?.bounds ?: range, line)
    }
    operator fun plus(rhs: FanCoordinate) = combine("+", rhs, bounds + rhs.bounds)
    operator fun minus(rhs: FanCoordinate) = combine("-", rhs, bounds - rhs.bounds)
    operator fun times(rhs: FanCoordinate) = combine("*", rhs, bounds * rhs.bounds)
    fun periodic(sine: Boolean): FanCoordinate {
        val range = if (sine) bounds.sinDegrees() else bounds.cosDegrees()
        val line = affine?.periodic(sine, bounds, range, facts) as? AffineValue
        return FanCoordinate(line?.bounds ?: range, line)
    }
}

private data class FanVertex(val x: FanCoordinate, val y: FanCoordinate) {
    operator fun minus(other: FanVertex) = FanVertex(x - other.x, y - other.y)
    operator fun plus(other: FanVertex) = FanVertex(x + other.x, y + other.y)
}

private fun cross(a: FanVertex, b: FanVertex, p: FanVertex): RealInterval {
    val dx = b.x.bounds - a.x.bounds
    val dy = b.y.bounds - a.y.bounds
    val naive = dx * (p.y.bounds - a.y.bounds) - dy * (p.x.bounds - a.x.bounds)
    if (naive.lower > 0 || naive.upper < 0) return naive
    val d = p - a
    // Scale by each endpoint separately: subtracting the two constants
    // first would turn the edge coefficient into a nonconstant enclosure.
    return (b.x * d.y - a.x * d.y - b.y * d.x + a.y * d.x).bounds
}

private fun RealInterval.sign() = when {
    lower > 0 -> 1
    upper < 0 -> -1
    else -> 0
}

// Vertex 0 is the fan centre. All other rays lie within the same open
// half-turn from ray 1 and are strictly ordered. Consecutive triangles
// therefore have positive area and disjoint interiors, even for a concave fan.
private fun validateFan(points: List<FanVertex>): Int {
    val origin = points[0]
    val winding = cross(origin, points[1], points[2]).sign()
    if (winding == 0 || (2 until points.size).any {
            cross(origin, points[1], points[it]).sign() != winding ||
                cross(origin, points[it - 1], points[it]).sign() != winding
        }) reject("expected a simple, strictly ordered polygon fan")
    return winding
}

private data class FanPrism(
    val vertices: List<FanVertex>, val offset: FanVertex, val bottom: RealInterval, val top: RealInterval,
    val winding: Int, val local: List<FanVertex>,
) {
    val x = RealInterval(vertices.minOf { it.x.bounds.lower }, vertices.maxOf { it.x.bounds.upper }) + offset.x.bounds
    val y = RealInterval(vertices.minOf { it.y.bounds.lower }, vertices.maxOf { it.y.bounds.upper }) + offset.y.bounds

    // A single edge can separate the whole fan. To certify penetration,
    // membership in every open half-plane suffices: this is the polygon's
    // kernel and hence a subset of its interior, also for nonconvex fans.
    fun classify(other: FanPrism): Boolean? {
        val delta = other.offset - offset
        val points = other.vertices.map { it + delta }
        val inside = BooleanArray(points.size) { true }
        for (i in vertices.indices) {
            val a = vertices[i]
            val b = vertices[(i + 1) % vertices.size]
            var outside = supporting[i]
            for ((j, point) in points.withIndex()) {
                val side = cross(a, b, point).sign()
                if (side != winding) inside[j] = false
                if (side != -winding) outside = false
            }
            if (outside) return false
        }
        if (inside.any { it }) return true
        return null
    }

    private val supporting by lazy {
        vertices.indices.map { i ->
            val j = (i + 1) % vertices.size
            vertices.indices.all { k ->
                i == k || j == k || cross(local[i], local[j], local[k]).sign() == winding
            }
        }
    }
}

private val fragments = setOf("\$fn", "\$fa", "\$fs")

private fun prism(source: BoundsNode): FanPrism {
    var node = source
    fun descend(): BoundsNode = node.children.singleOrNull() ?: reject("expected one child")
    fun argument(name: String) = geometryArguments(node.labels, node.values, listOf(name))[name]
    val translation = if (node.operator == "translate") {
        val v = argument("v") as? List<*> ?: reject("expected translation vector")
        if (v.size != 3) reject("expected 3D translation")
        node = descend()
        v.map(FanCoordinate::of)
    } else List(3) { FanCoordinate.of(0.0) }
    val angle = if (node.operator == "rotate") {
        val a = FanCoordinate.of(argument("a"))
        node = descend()
        a
    } else null
    if (node.operator != "linear_extrude") reject("expected straight extrusion")
    val args = geometryArguments(node.labels, node.values, listOf("height"), fragments)
    if (fragments.any { it in args && (args[it] as? Number)?.toDouble()?.let { d -> d.isFinite() && d >= 0 } != true })
        reject("invalid fragment settings")
    val height = FanCoordinate.of(args["height"]).bounds
    if (height.lower <= 0.0) reject("expected positive height")
    node = descend()
    if (node.operator != "polygon" || node.children.isNotEmpty()) reject("expected one simple polygon")
    val polygon = argument("points") as? List<*> ?: reject("expected polygon points")
    if (polygon.size !in 3..128) reject("expected 3 to 128 vertices")
    val local = polygon.map { p ->
        if (p !is List<*> || p.size != 2 || p.any { it !is Number }) reject("expected fixed 2D profile")
        FanVertex(FanCoordinate.of(p[0]), FanCoordinate.of(p[1]))
    }
    val winding = validateFan(local)
    val vertices = if (angle == null) local else {
        val c = angle.periodic(false)
        val s = angle.periodic(true)
        local.map { p -> FanVertex(c * p.x - s * p.y, s * p.x + c * p.y) }
    }
    val z = translation[2].bounds
    return FanPrism(vertices, FanVertex(translation[0], translation[1]), z, z + height, winding, local)
}

private fun group(node: BoundsNode): List<BoundsNode> =
    if (node.operator == "union" && node.labels.isEmpty()) node.children.flatMap(::group) else listOf(node)

internal fun isPrismPair(roots: List<BoundsNode>): Boolean {
    val root = roots.flatMap(::group).singleOrNull() ?: return false
    if (root.operator != "intersection" || root.children.size != 2) return false
    return root.children.all { side ->
        group(side).all { part ->
            var node = part
            if (node.operator == "translate") node = node.children.singleOrNull() ?: return false
            if (node.operator == "rotate") {
                if (node.values.size != 1 || node.values[0] is List<*>) return false
                node = node.children.singleOrNull() ?: return false
            }
            if (node.operator != "linear_extrude" ||
                node.labels.none { it == null || it == "height" } ||
                node.labels.any { it != null && it != "height" && (it !is String || it !in fragments) }) return false
            val polygon = node.children.singleOrNull() ?: return false
            polygon.operator == "polygon" && polygon.labels.size == 1
        }
    }
}

private fun separated(a: RealInterval, b: RealInterval) = a.upper < b.lower || a.lower > b.upper

// A separating line need not follow a polygon edge. For one of the four
// quadrants seek a normal (sx, t*sy), t > 0. Each pair of vertex envelopes
// imposes dx + t*dy > 0 on the directional minima. Round the admissible
// interval inwards. A nonempty intersection strictly separates both hulls.
private fun separatesHulls(a: FanPrism, b: FanPrism): Boolean {
    fun feasible(sx: Int, sy: Int): Boolean {
        var low = 0.0
        var high = Double.POSITIVE_INFINITY
        val deltaX = a.offset.x.bounds - b.offset.x.bounds
        val deltaY = a.offset.y.bounds - b.offset.y.bounds
        for (v in a.vertices) for (w in b.vertices) {
            val x = v.x.bounds - w.x.bounds + deltaX
            val y = v.y.bounds - w.y.bounds + deltaY
            val dx = if (sx > 0) x.lower else -x.upper
            val dy = if (sy > 0) y.lower else -y.upper
            when {
                dy > 0.0 -> low = maxOf(low, Math.nextUp(-dx / dy))
                dy < 0.0 -> high = minOf(high, Math.nextDown(-dx / dy))
                dx <= 0.0 -> return false
            }
            if (low >= high) return false
        }
        return true
    }
    return feasible(1, 1) || feasible(-1, 1) || feasible(1, -1) || feasible(-1, -1)
}

private fun overlaps(a: FanPrism, b: FanPrism): Boolean? {
    if (a.top.upper < b.bottom.lower || b.top.upper < a.bottom.lower ||
        separated(a.x, b.x) || separated(a.y, b.y) || separatesHulls(a, b)) return false
    val xy = a.classify(b) ?: b.classify(a)
    if (xy == false) return false
    if (xy == true && a.top.lower > b.bottom.upper && b.top.lower > a.bottom.upper) return true
    return null
}

/** True means positive volume throughout the parameter box. False means
 * strict separation throughout. Mere contact may require refinement. */
internal fun idealPrismIntersection(roots: List<BoundsNode>, maxNodes: Int, result: JsonObject): Boolean? {
    val root = roots.flatMap(::group).singleOrNull() ?: reject("expected one intersection")
    if (root.operator != "intersection" || root.labels.isNotEmpty() || root.children.size != 2)
        reject("expected two operands of intersection")
    val (left, right) = root.children.map { group(it) }
    fun cost(parts: List<BoundsNode>) = parts.sumOf { part ->
        val leaf = generateSequence(part) { it.children.singleOrNull() }.last()
        (leaf.values.singleOrNull() as? List<*>)?.size?.toLong() ?: 1L
    }
    if (left.isEmpty() || right.isEmpty()) reject("empty operand")
    if (cost(left) > maxNodes / cost(right).coerceAtLeast(1L))
        throw DiagramBudgetExceeded("Ideal prism vertex pair budget exceeded")
    val first = left.map(::prism)
    val second = right.map(::prism)
    var hits = 0
    var separated = 0
    val witness = JsonArray()
    for ((i, a) in first.withIndex()) for ((j, b) in second.withIndex()) {
        when (overlaps(a, b)) {
            true -> {
                if (hits == 0) { witness.add(i); witness.add(j) }
                hits++
            }
            false -> separated++
            null -> Unit
        }
    }
    val pairs = first.size * second.size
    if (hits > 0) result.add("firstPenetration", witness)
    result.addProperty("pairs", pairs)
    result.addProperty("separated", separated)
    result.addProperty("penetrating", hits)
    return when {
        hits > 0 -> true
        separated == pairs -> false
        else -> null
    }
}
