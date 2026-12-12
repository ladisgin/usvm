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

// Each entry bounds the attained minimum and maximum along one axis.
private data class EndPlanes(val low: RealInterval, val high: RealInterval)

// OpenSCAD 2021.01 primitives.cc places vertices at longitude 2*pi*j/n.
// For odd n, -X is between vertices. Y uses the nearest vertex to pi/2.
// Return (min X, max Y). Max X is r, min Y is -max Y. The caller must
// include a guard for native vertex conversion and fixed-angle rounding.
internal fun radialExtrema(radius: RealInterval, n: Int): Pair<RealInterval, RealInterval> {
    val west = if (n % 2 == 0) 1.0 else StrictMath.cos(Math.PI / n)
    val north = StrictMath.cos(2 * Math.PI * abs(n / 4.0 - Math.rint(n / 4.0)) / n)
    return -(radius * RealInterval(west, west)) to radius * RealInterval(north, north)
}

private fun radialPlanes(radius: RealInterval, n: Int): List<EndPlanes> {
    val (xMin, y) = radialExtrema(radius, n)
    return listOf(EndPlanes(xMin + planeSlack, radius + planeSlack), EndPlanes(-y + planeSlack, y + planeSlack))
}

private fun validResolution(args: Map<String, Any?>): Boolean =
    listOf("\$fa", "\$fs").all { key ->
        key !in args || (args[key] as? Number)?.toDouble()?.let { it.isFinite() && it >= 0.01 } == true
    }

internal data class FacetedSphere(val radius: RealInterval, val facets: Int) {
    val rings = (facets + 1) / 2
    val pole = StrictMath.cos(Math.PI / (2 * rings))
}

internal fun facetedSphere(labels: List<*>, values: List<*>, travel: Double): FacetedSphere? {
    val args = geometryArguments(labels, values, listOf("r"), setOf("d", "\$fn", "\$fa", "\$fs"))
    if (!validResolution(args) || ("r" in args && "d" in args)) return null
    val facets = (args["\$fn"] as? Number)?.toDouble() ?: return null
    if (facets !in 3.0..64.0 || facets != Math.rint(facets)) return null
    val r = if ("d" in args) (dimension(args["d"]) ?: return null) * half
            else dimension(args.getOrDefault("r", 1)) ?: return null
    if (r.lower <= facets * 0.03125 || r.upper + travel > 64) return null
    return FacetedSphere(r, facets.toInt())
}

private fun spherePlanes(node: BoundsNode, travel: Double): List<EndPlanes>? {
    val sphere = facetedSphere(node.labels, node.values, travel) ?: return null
    // Ring centres are offset by half a latitude step. Only odd counts reach the equator.
    val z = sphere.radius * RealInterval(sphere.pole, sphere.pole)
    val widest = if (sphere.rings % 2 == 0) z else sphere.radius
    return radialPlanes(widest, sphere.facets) + EndPlanes(-z + planeSlack, z + planeSlack)
}

private fun prismPlanes(node: BoundsNode, travel: Double): List<EndPlanes>? {
    val section = node.children.singleOrNull() ?: return null
    if (section.operator != "square" || section.children.isNotEmpty()) return null
    val args = geometryArguments(node.labels, node.values, listOf("height"), setOf("center", "\$fn", "\$fa", "\$fs"))
    val square = geometryArguments(section.labels, section.values, listOf("size", "center"))
    val size = square.getOrDefault("size", 1)
    val xy = if (size is List<*> && size.size == 2) size.map { dimension(it) ?: return null }
             else dimension(size)?.let { listOf(it, it) } ?: return null
    val h = dimension(args["height"]) ?: return null
    val fn = (args.getOrDefault("\$fn", 0) as? Number)?.toDouble() ?: return null
    if (!validResolution(args) || fn !in 0.0..256.0 || fn != Math.rint(fn)) return null
    val centeredXY = square.getOrDefault("center", false) as? Boolean ?: return null
    val centeredZ = args.getOrDefault("center", false) as? Boolean ?: return null
    // The planar grid (2^-16) fits in planeSlack and cannot collapse either edge.
    return (xy + h).mapIndexed { i, length ->
        if (length.lower < 0.03125 || length.upper + travel > 64) return null
        val centered = if (i == 2) centeredZ else centeredXY
        val high = if (centered) length * half else length
        val low = if (centered) -high else origin
        EndPlanes(low + planeSlack, high + planeSlack)
    }
}

private data class Prism(val exterior: List<EndPlanes>, val opening: List<EndPlanes>? = null)

// A strictly nested rectangular cutout preserves all six outer support
// planes. Keep both rings separated across the entire parameter box. The
// minimum wall exceeds 2000 cells of the 2^-16 planar Clipper grid, so
// truncation and polygon cleanup cannot merge the loops or lose a corner.
private fun prism(node: BoundsNode, travel: Double): Prism? {
    val section = node.children.singleOrNull() ?: return null
    if (section.operator != "difference") return prismPlanes(node, travel)?.let { Prism(it) }
    if (section.labels.isNotEmpty() || section.children.size != 2) return null
    fun loop(index: Int) = prismPlanes(node.copy(children = listOf(section.children[index])), travel)
    val exterior = loop(0) ?: return null
    val opening = loop(1) ?: return null
    for (i in 0..1) {
        if (opening[i].low.lower - exterior[i].low.upper < 0.03125 ||
            exterior[i].high.lower - opening[i].high.upper < 0.03125) return null
    }
    return Prism(exterior, opening.take(2))
}

// The arms must protrude on both sides along opposite axes. This keeps
// the twelve corners separated on the planar grid for the entire domain.
// A box spanning both arms may remain unknown even if their union covers it.
private fun crossedPrisms(node: BoundsNode, travel: Double): List<List<EndPlanes>>? {
    val group = node.children.singleOrNull()
    if (group != null && (group.operator != "union" || group.labels.isNotEmpty() || group.values.isNotEmpty()))
        return null
    val arms = group?.children ?: node.children
    if (arms.size != 2) return null
    val planes = arms.map {
        prismPlanes(node.copy(children = listOf(it)), travel) ?: return null
    }
    fun spans(a: EndPlanes, b: EndPlanes) =
        b.low.lower - a.low.upper >= 0.03125 && a.high.lower - b.high.upper >= 0.03125
    val (a, b) = planes
    return planes.takeIf {
        spans(a[0], b[0]) && spans(b[1], a[1]) || spans(b[0], a[0]) && spans(a[1], b[1])
    }
}

internal fun prismRelation(node: BoundsNode, probe: GeometryBox): BoxRelation? {
    if (node.operator != "linear_extrude") return null
    fun classify(axes: List<EndPlanes>) = intersectRelations(axes.mapIndexed { axis, plane ->
        slab(probe.axes[axis], plane.low, plane.high)
    })
    val planes = try {
        if (node.children.size == 2 || node.children.singleOrNull()?.operator == "union") {
            val arms = crossedPrisms(node, probe.translationMagnitude) ?: return null
            return unionRelations(arms.map(::classify))
        }
        prism(node, probe.translationMagnitude)
    } catch (_: UnsupportedOperationException) {
        // Other extrusion options can still use a fixed native section.
        null
    } ?: return null
    val outer = classify(planes.exterior)
    val inner = planes.opening?.let(::classify) ?: return outer
    return when {
        outer == BoxRelation.OUTSIDE || inner == BoxRelation.INSIDE -> BoxRelation.OUTSIDE
        outer == BoxRelation.INSIDE && inner == BoxRelation.OUTSIDE -> BoxRelation.INSIDE
        else -> BoxRelation.UNKNOWN
    }
}

private fun endPlanes(node: BoundsNode, travel: Double): List<EndPlanes?>? {
    if (node.operator == "linear_extrude") return prism(node, travel)?.exterior
    if (node.children.isNotEmpty()) return null
    val args: Map<String, Any?>
    val sizes: List<RealInterval?>
    val extent: Double
    var radial: List<EndPlanes>? = null
    when (node.operator) {
        "sphere" -> return spherePlanes(node, travel)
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
            if (!validResolution(args)) return null
            val keys = args.keys.intersect(setOf("r", "d", "r1", "r2", "d1", "d2"))
            if (keys !in listOf(emptySet(), setOf("r"), setOf("d"), setOf("r1", "r2"), setOf("d1", "d2"))) return null
            val radii = keys.map { key ->
                val value = dimension(args[key]) ?: return null
                if (key.startsWith("d")) value * half else value
            }.ifEmpty { listOf(RealInterval(1.0, 1.0)) }
            if (radii.any { it.lower <= facets * 0.03125 }) return null
            val widest = RealInterval(radii.maxOf { it.lower }, radii.maxOf { it.upper })
            extent = maxOf(height.upper, widest.upper)
            if (extent + travel <= 64) radial = radialPlanes(widest, facets.toInt())
        }
        else -> return null
    }
    if (extent + travel > 64) return null
    val centered = args.getOrDefault("center", false) as? Boolean ?: return null
    return sizes.mapIndexed { axis, size ->
        radial?.getOrNull(axis) ?: size?.let {
            val high = if (centered) it * half else it
            val low = if (centered) -high else origin
            EndPlanes(low + planeSlack, high + planeSlack)
        }
    }
}

// All nested unions share the quadratic fallback budget for one axis query.
private class PairBudget {
    private var remaining = 4096

    fun separated(parts: List<List<EndPlanes?>>): Boolean {
        val pairs = parts.size.toLong() * (parts.size - 1) / 2
        if (pairs > remaining) return false
        remaining -= pairs.toInt()
        for (i in parts.indices) for (j in 0 until i) {
            val gap = (0..2).any { axis ->
                val a = parts[i][axis] ?: return@any false
                val b = parts[j][axis] ?: return@any false
                a.high.upper < b.low.lower || b.high.upper < a.low.lower
            }
            if (!gap) return false
        }
        return true
    }
}

private fun separatedUnion(parts: List<List<EndPlanes?>>, budget: PairBudget): List<EndPlanes?>? {
    if (parts.isEmpty()) return null
    if (parts.size == 1) return parts.single()

    // Prefer a sorted sweep on a common axis. Otherwise each pair needs
    // its own strict gap over the entire domain, including plane guards.
    val projections = (0..2).map { axis -> parts.mapNotNull { it[axis] } }
    val separated = projections.any { projection ->
        projection.size == parts.size && projection.sortedBy { it.low.lower }
            .zipWithNext().all { (a, b) -> a.high.upper < b.low.lower }
    }
    if (!separated && !budget.separated(parts)) return null
    return projections.map { extents ->
        if (extents.size != parts.size) null
        else EndPlanes(
            RealInterval(extents.minOf { it.low.lower }, extents.minOf { it.low.upper }),
            RealInterval(extents.maxOf { it.high.lower }, extents.maxOf { it.high.upper })
        )
    }
}

internal fun solidAxisBounds(roots: List<BoundsNode>, axis: Int): Pair<RealInterval, RealInterval>? {
    val budget = PairBudget()
    fun bounds(nodes: List<BoundsNode>, travel: Double, transforms: Int): List<EndPlanes?>? {
        val parts = nodes.map { node ->
            when (node.operator) {
                "union" -> {
                    if (node.labels.isNotEmpty()) return null
                    bounds(node.children, travel, transforms)
                }
                "translate" -> {
                    val args = geometryArguments(node.labels, node.values, listOf("v"))
                    val vector = triple(args["v"]) ?: return null
                    val moved = travel + vector.maxOf { it.magnitude() }
                    if (transforms == 8 || moved > 64) return null
                    // Check separation in the local frame. A shared uncertain shift
                    // cancels in every gap. The leaf guard still covers the whole
                    // transform chain and each interval addition rounds outwards.
                    val local = bounds(node.children, moved, transforms + 1) ?: return null
                    local.mapIndexed { i, plane ->
                        plane?.let { EndPlanes(it.low + vector[i], it.high + vector[i]) }
                    }
                }
                "rotate" -> {
                    if (transforms == 8) return null
                    val rotation = QuarterTurns.parse(node.labels, node.values) ?: return null
                    val planes = bounds(node.children, travel, transforms + 1) ?: return null
                    rotation.apply(planes, inverse = false) { plane ->
                        plane?.let { EndPlanes(-it.high, -it.low) }
                    }
                }
                else -> endPlanes(node, travel)
            } ?: return null
        }
        return separatedUnion(parts, budget)
    }
    val extent = bounds(roots, 0.0, 0)?.get(axis) ?: return null
    return extent.low to extent.high
}

/** Attained supports of a single, rigidly transformed polygonal cylinder.
 * Empty unions are neutral, including through transforms. Unknown shapes
 * and a second solid invalidate the whole proof, never just one branch.
 * The caller restricts this calculation to finite 2021.01 CGAL queries. */
internal fun cylinderAxisBounds(roots: List<BoundsNode>, axis: Int): Pair<RealInterval, RealInterval>? {
    var result: Pair<RealInterval, RealInterval>? = null
    fun visit(nodes: List<BoundsNode>, direction: List<RealInterval>, offset: RealInterval,
              travel: Double, transforms: Int): Boolean {
        if (transforms > 8 || travel > 64) return false
        for (node in nodes) {
            val ok = when (node.operator) {
                "union" -> node.labels.isEmpty() && visit(node.children, direction, offset, travel, transforms)
                "rotate" -> {
                    val angle = geometryArguments(node.labels, node.values, listOf("a"))["a"]
                    val a = triple(angle) ?: return false
                    if (a.any { it.magnitude() > 360 }) return false
                    visit(node.children, inverseEuler(direction, a), offset, travel, transforms + 1)
                }
                "translate" -> {
                    val shift = triple(geometryArguments(node.labels, node.values, listOf("v"))["v"]) ?: return false
                    val moved = travel + shift.sumOf { it.magnitude() }
                    if (moved > 64) return false
                    val projection = shift.indices.fold(offset) { acc, i -> acc + direction[i] * shift[i] }
                    visit(node.children, direction, projection, moved, transforms + 1)
                }
                "cylinder" -> {
                    if (result != null || node.children.isNotEmpty()) return false
                    result = projectedCylinder(node, direction, offset, travel) ?: return false
                    true
                }
                else -> false
            }
            if (!ok) return false
        }
        return true
    }
    val direction = List(3) { if (it == axis) RealInterval(1.0, 1.0) else origin }
    return if (visit(roots, direction, origin, 0.0, 0)) result else null
}

private fun projectedCylinder(node: BoundsNode, direction: List<RealInterval>, offset: RealInterval,
                              travel: Double): Pair<RealInterval, RealInterval>? {
    val args = geometryArguments(node.labels, node.values, listOf("h", "r1", "r2", "center"),
        setOf("r", "d", "\$fn", "\$fa", "\$fs"))
    if ("r1" in args || "r2" in args || ("d" in args && "r" in args) || !validResolution(args)) return null
    fun number(key: String, default: Double) = (args.getOrDefault(key, default) as? Number)?.toDouble()
    val h = number("h", 1.0) ?: return null
    val r = if ("d" in args) (number("d", 2.0) ?: return null) / 2 else number("r", 1.0) ?: return null
    if (h !in 0.03125..64.0 || r !in 0.03125..64.0 || h + r + travel > 64) return null
    val centered = args.getOrDefault("center", false) as? Boolean ?: return null
    val fn = number("\$fn", 0.0) ?: return null
    // Calc::get_fragments_from_r (2021.01). Only integral explicit
    // counts are accepted. The automatic case uses the same binary64
    // operations and order as Calc, with no clamped or tiny dimensions.
    val n = if (fn == 0.0) {
        val fa = number("\$fa", 12.0) ?: return null
        val fs = number("\$fs", 2.0) ?: return null
        kotlin.math.ceil(maxOf(5.0, minOf(360.0 / fa, r * 2 * Math.PI / fs)))
    } else fn
    if (n !in 3.0..256.0 || n != Math.rint(n) || r <= n * 0.03125) return null

    // The prism is the Cartesian product of the regular n-gon and its
    // height interval. Project both independently. Using the full circle
    // instead of the longitudes would overestimate oblique or odd facets.
    val (x, y, z) = direction
    val radius = RealInterval(r, r)
    val rim = List(n.toInt()) { j ->
        val degrees = 360.0 * j / n
        val angle = RealInterval(degrees, degrees)
        radius * (x * angle.cosDegrees() + y * angle.sinDegrees())
    }
    val dz = z * RealInterval(h, h)
    val caps = if (centered) listOf(-dz * half, dz * half) else listOf(origin, dz)
    fun minimum(v: List<RealInterval>) = RealInterval(v.minOf { it.lower }, v.minOf { it.upper })
    fun maximum(v: List<RealInterval>) = RealInterval(v.maxOf { it.lower }, v.maxOf { it.upper })
    val shift = offset + planeSlack
    return minimum(rim) + minimum(caps) + shift to maximum(rim) + maximum(caps) + shift
}
