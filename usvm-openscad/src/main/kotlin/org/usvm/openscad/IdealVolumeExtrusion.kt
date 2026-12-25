package org.usvm.openscad

import org.usvm.approximation.RealInterval
import kotlin.math.abs

private val zero = RealInterval(0.0, 0.0)
private val half = RealInterval(0.5, 0.5)
private val fragments = setOf("\$fn", "\$fa", "\$fs", "\$fe")

private fun numeric(value: Any?): RealInterval? = intervalBoundsOrNull(value) ?:
    (value as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { RealInterval(it, it) }

private fun separated(a: VolumeAxes, b: VolumeAxes) =
    a.indices.any { a[it].upper < b[it].lower || a[it].lower > b[it].upper }

private class Section(
    val bounds: VolumeAxes,
    val polygon: List<VolumeAxes>? = null,
    val contains: (VolumeAxes) -> Boolean,
)

private fun side(a: VolumeAxes, b: VolumeAxes, box: VolumeAxes): Int {
    val cross = (b[0] - a[0]) * (box[1] - a[1]) - (b[1] - a[1]) * (box[0] - a[0])
    return when {
        cross.lower > 0 -> 1
        cross.upper < 0 -> -1
        else -> 0
    }
}

// Only a supporting edge can separate the entire filled polygon. At a
// reflex vertex the other vertices can lie on both sides of its line.
private fun outsideEdge(vertices: List<VolumeAxes>, p: VolumeAxes, charge: () -> Unit): Boolean =
    vertices.indices.any { i ->
        charge()
        val j = (i + 1) % vertices.size
        val sign = side(vertices[i], vertices[j], p)
        sign != 0 && vertices.indices.all { k ->
            charge()
            k == i || k == j || side(vertices[i], vertices[j], vertices[k]) == -sign
        }
    }

// Strict orientation of every edge wrt the entire probe makes the rays
// from each probe point to consecutive vertices turn in the same direction
// by less than pi. One turn (not e.g. a pentagram's two) gives a simple
// polygon fan covering the probe. Count crossings of the positive X ray
// from a single corner; the orientation bounds hold on the entire box.
private fun inFan(vertices: List<VolumeAxes>, box: VolumeAxes, charge: () -> Unit): Boolean {
    var winding = 0
    var crossings = 0
    val y = box[1].lower
    for (i in vertices.indices) {
        charge()
        val a = vertices[i]
        val b = vertices[(i + 1) % vertices.size]
        val sign = side(a, b, box)
        if (sign == 0) return false
        if (winding != 0 && winding != sign) return false
        winding = sign
        if (sign > 0 && a[1].lower <= y && b[1].lower > y ||
            sign < 0 && b[1].lower <= y && a[1].lower > y) crossings++
    }
    return crossings == 1
}

// The envelope check on the leaf already validates the square's two
// positive dimensions. Keep the faces separate for moving dimensions.
private fun squareFaces(n: BoundsNode): List<Pair<RealInterval, RealInterval>>? {
    val args = geometryArguments(n.labels, n.values, listOf("size", "center"))
    val size = args.getOrDefault("size", 1) ?: return null
    val axes = if (size is List<*>) size else listOf(size, size)
    return axes.map {
        val h = numeric(it) ?: return null
        if (args["center"] == true) -(h * half) to h * half else zero to h
    }
}

private fun base(n: BoundsNode, charge: () -> Unit, outer: VolumeAxes? = null): Section? {
    if (n.operator !in setOf("circle", "square", "polygon")) return null
    val bounds = outer ?: idealProfileEnvelope(n, null, charge)?.takeIf { it.size == 2 } ?: return null
    return when (n.operator) {
        "square" -> {
            val faces = squareFaces(n) ?: return null
            Section(bounds) { box ->
                charge()
                faces.indices.all { i -> slab(box[i], faces[i].first, faces[i].second, 0.0) == BoxRelation.INSIDE }
            }
        }
        "circle" -> {
            val args = idealCircleArguments(n)
            if (args["d"] == null && args["r"] == null && ("d" in args || "r" in args)) return null
            val radius = if (args["d"] != null) (numeric(args["d"]) ?: return null) * half
                else numeric(args["r"] ?: 1) ?: return null
            val fn = (args["\$fn"] as? Number)?.toDouble() ?: 0.0
            // Every regular polygon with n >= 3 contains the disk of
            // radius r/2. For n >= 8, cos(pi/n) > 0.9.
            val factor = if (radius.lower >= .001 && fn in 8.0..1e6) RealInterval(.9, .9) else half
            val limit = radius * factor
            Section(bounds) { (x, y) ->
                charge()
                (x * x + y * y).upper < (limit * limit).lower
            }
        }
        "polygon" -> {
            val args = geometryArguments(n.labels, n.values, listOf("points", "paths", "convexity"))
            val points = args["points"] as? List<*> ?: return null
            if (args["paths"] != null || points.size !in 3..128) return null
            val vertices = points.map { point ->
                if (point !is List<*> || point.size != 2) return null
                point.map { v -> numeric(v)?.takeIf { it.lower == it.upper } ?: return null }
            }
            Section(bounds, vertices) { p -> inFan(vertices, p, charge) }
        }
        else -> null
    }
}

/** Share the section tests with straight extrusions. A failed fan or
 * inscribed disk test says nothing about the exterior of the profile. */
internal fun idealAreaPrimitive(n: BoundsNode, outer: VolumeAxes, charge: () -> Unit): VolumePrimitive? {
    val profile = base(n, charge, outer) ?: return null
    // Only an original planar query may use the open rectangle. The
    // profile of a sweep still uses the strict predicate in base().
    val rectangle: ((IdealPrismFrame, Boolean) -> BoxRelation)? = if (n.operator == "square") {
        val args = geometryArguments(n.labels, n.values, listOf("size", "center"))
        val size = args.getOrDefault("size", 1)
        val axes = if (size is List<*>) size else listOf(size, size)
        val sizes = axes.map { (numeric(it) ?: return null) to (it as? AffineValue)?.motion }
        val centered = args["center"] == true
        { frame, open ->
            charge()
            frame.rectangle(sizes, centered, open)
        }
    } else null
    return VolumePrimitive(outer, rectangle = rectangle) { p ->
        when {
            separated(outer, p) -> BoxRelation.OUTSIDE
            profile.contains(p) -> BoxRelation.INSIDE
            profile.polygon?.let { outsideEdge(it, p, charge) } == true -> BoxRelation.OUTSIDE
            else -> BoxRelation.UNKNOWN
        }
    }
}

private fun joined(
    parts: List<Section>, nodes: List<BoundsNode>, covers: IdealProfileCovers,
): (VolumeAxes) -> Boolean {
    if (parts.size == 1) return parts.single().contains
    val across = covers.union(nodes)
    return { p -> parts.any { it.contains(p) } || across(p) }
}

private fun section(n: BoundsNode, covers: IdealProfileCovers, charge: () -> Unit): Section? {
    charge()
    if (n.children.isEmpty()) return base(n, charge)
    if (n.operator == "offset") {
        val child = n.children.singleOrNull() ?: return null
        if (child.operator != "square" && child.operator != "offset") return null
        val source = section(child, covers, charge) ?: return null
        val bounds = idealProfileEnvelope(n, source.bounds, charge) ?: return null
        val args = geometryArguments(n.labels, n.values, listOf("r"), fragments + setOf("delta", "chamfer"))
        // An inward miter on a rectangle moves all four sides in by
        // -delta. Test the entire enlarged probe against the original
        // rectangle, even when the erosion may collapse one dimension.
        val margin = if ("delta" in args) {
            if (child.operator != "square" || args["chamfer"] == true) return null
            val delta = numeric(args["delta"]) ?: return null
            if (delta.upper > 0.0) return null
            RealInterval(delta.lower, -delta.lower)
        } else {
            // Outward rounding retains the core. Its outer envelope above
            // must still include the added rim, including in a difference.
            val radius = numeric(args["r"]) ?: return null
            when {
                radius.lower >= 0.0 -> null
                // An inward disk offset of a rectangle retains the
                // probe if its entire radius-neighbourhood fits.
                radius.upper <= 0.0 && child.operator == "square" -> RealInterval(radius.lower, -radius.lower)
                else -> return null
            }
        }
        return Section(bounds) { p ->
            charge()
            source.contains(if (margin == null) p else p.map { it + margin })
        }
    }
    val transformed = n.operator in setOf("translate", "rotate", "scale", "multmatrix")
    if (!transformed && n.operator !in setOf("union", "difference", "hull", "intersection")) return null
    val parts = n.children.map { section(it, covers, charge) ?: return null }
    val bounds = List(2) { i ->
        RealInterval(parts.minOf { it.bounds[i].lower }, parts.maxOf { it.bounds[i].upper })
    }
    if (transformed) {
        val map = volumeMap(n, 2)
        val inverse = map.inverse ?: return null
        // Pull back once so an uncertain common translation moves the
        // seam and both adjacent strips together.
        val contains = joined(parts, n.children, covers)
        return Section(map.forward(bounds)) { p ->
            charge()
            contains(inverse(p))
        }
    }
    if (n.labels.isNotEmpty()) return null
    return when (n.operator) {
        "union", "hull" -> {
            val contains = joined(parts, n.children, covers)
            Section(bounds) { p -> charge(); contains(p) }
        }
        "intersection" -> Section(bounds) { p -> charge(); parts.all { it.contains(p) } }
        "difference" -> Section(parts.first().bounds) { p ->
            charge()
            parts.first().contains(p) && (1 until parts.size).all { i ->
                charge()
                separated(parts[i].bounds, p)
            }
        }
        else -> null
    }
}

internal data class Sweep(
    val low: RealInterval, val high: RealInterval, val angle: Double, val height: Any?, val centered: Boolean,
)

internal fun sweepArguments(n: BoundsNode) = geometryArguments(n.labels, n.values, listOf("height"),
    fragments + setOf("center", "convexity", "twist", "slices", "scale"))

internal fun unscaledSweep(n: BoundsNode): Sweep? {
    val args = sweepArguments(n)
    val scale = args["scale"] ?: 1
    val factors = if (scale is List<*>) scale else listOf(scale, scale)
    if (factors.size != 2 || factors.any { (it as? Number)?.toDouble() != 1.0 }) return null
    return sweepExtent(args)
}

internal fun sweepExtent(args: Map<String, Any?>): Sweep? {
    val height = args.getOrDefault("height", 100)
    val h = numeric(height) ?: return null
    if (h.lower <= 0) return null
    val centered = (args["center"] ?: false) as? Boolean ?: return null
    val low = if (centered) -(h * half) else zero
    val high = if (centered) h * half else h
    val twist = numeric(args["twist"] ?: 0) ?: return null
    return Sweep(low, high, maxOf(abs(twist.lower), abs(twist.upper)), height, centered)
}

/** The origin belongs to every valid unshifted circle. Adding that point
 * preserves the entire square, so a straight sweep contains its prism.
 * This inner stock must never be used to prove exclusion from the sum. */
internal fun extrudedCore(node: BoundsNode, charge: () -> Unit): RoundStock? {
    fun unwrap(raw: BoundsNode): BoundsNode? {
        var n = raw
        charge()
        while (n.operator == "union" && n.labels.isEmpty() && n.values.isEmpty()) {
            n = n.children.singleOrNull() ?: return null
            charge()
        }
        return n
    }
    val prism = unwrap(node) ?: return null
    if (prism.operator != "linear_extrude") return null
    val (low, high, angle) = unscaledSweep(prism) ?: return null
    if (angle != 0.0) return null
    val profile = unwrap(prism.children.singleOrNull() ?: return null) ?: return null
    val square = when (profile.operator) {
        "square" -> profile
        "minkowski" -> {
            if (profile.children.size != 2 || profile.labels.isNotEmpty() || profile.values.isNotEmpty()) return null
            val parts = profile.children.map { unwrap(it) ?: return null }
            val circle = parts.singleOrNull { it.operator == "circle" } ?: return null
            idealProfileEnvelope(circle, null, charge) ?: return null
            parts.singleOrNull { it.operator == "square" } ?: return null
        }
        else -> return null
    }
    idealProfileEnvelope(square, null, charge) ?: return null
    val faces = squareFaces(square) ?: return null
    return RoundStock(faces.map { it.first } + low, faces.map { it.second } + high)
}

// A triangle swept without twist and with one scale factor has a
// triangular section at every interior height, even for a zero top.
// Scale the vertices instead of dividing by a possibly tiny section.
// Strict equal edge signs certify the interior in either winding and
// exclude degenerate triangles for every parameter in the input box.
private fun triangularSweep(n: BoundsNode, outer: VolumeAxes, charge: () -> Unit): VolumePrimitive? {
    var profile = n.children.singleOrNull() ?: return null
    while (profile.operator == "union" && profile.labels.isEmpty() && profile.values.isEmpty()) {
        charge()
        profile = profile.children.singleOrNull() ?: return null
    }
    if (profile.operator != "polygon" || profile.children.isNotEmpty()) return null
    val polygon = geometryArguments(profile.labels, profile.values, listOf("points", "paths", "convexity"))
    val points = polygon["points"] as? List<*> ?: return null
    if (polygon["paths"] != null || points.size != 3) return null
    val vertices = points.map { point ->
        charge()
        if (point !is List<*> || point.size != 2) return null
        point.map { numeric(it) ?: return null }
    }
    val args = sweepArguments(n)
    val (low, high, angle, rawHeight, centered) = sweepExtent(args) ?: return null
    val height = numeric(rawHeight) ?: return null
    val scale = numeric(args.getOrDefault("scale", 1)) ?: return null
    if (scale.lower < 0.0 || angle != 0.0) return null
    val one = RealInterval(1.0, 1.0)
    return VolumePrimitive(outer, deferredSeed = true) { p ->
        val axial = slab(p[2], low, high, 0.0)
        if (axial != BoxRelation.INSIDE) return@VolumePrimitive axial
        val t = if (centered) p[2] / height + half else p[2] / height
        val factor = one + t * (scale - one)
        if (factor.lower <= 0.0) return@VolumePrimitive BoxRelation.UNKNOWN
        val section = vertices.map { v -> v.map { it * factor } }
        val winding = side(section[0], section[1], p)
        if (winding != 0 && side(section[1], section[2], p) == winding &&
            side(section[2], section[0], p) == winding) BoxRelation.INSIDE else BoxRelation.UNKNOWN
    }
}

/** Strict interior for an unscaled straight prism, and strict exterior
 * from the swept envelopes of separate planar operands even with twist.
 * A union distributes over the sweep. A hull or difference must stay whole. */
internal fun idealVolumeExtrusion(
    n: BoundsNode, outer: VolumeAxes?, covers: IdealProfileCovers = IdealProfileCovers(), charge: () -> Unit,
): VolumePrimitive? {
    if (n.operator != "linear_extrude" || outer?.size != 3 || n.children.isEmpty()) return null
    val (low, high, angle, height, centered) = unscaledSweep(n) ?: return triangularSweep(n, outer, charge)
    val parts = mutableListOf<Section>()
    fun add(child: BoundsNode): Boolean {
        if (child.operator == "union" && child.labels.isEmpty()) {
            charge()
            return child.children.all(::add)
        }
        parts.add(section(child, covers, charge) ?: return false)
        return true
    }
    if (!n.children.all(::add) || parts.isEmpty()) return triangularSweep(n, outer, charge)
    val contains = joined(parts, n.children, covers)
    // Include both twist conventions, all intermediate angles and the
    // straight chords between successive positions of the same component.
    val sweep = if (angle == 0.0) parts.map { it.bounds } else {
        val range = RealInterval(-angle, angle)
        val c = range.cosDegrees()
        val s = range.sinDegrees()
        parts.map { part ->
            val (x, y) = part.bounds
            listOf(x * c - y * s, y * c + x * s)
        }
    }
    fun relation(p: VolumeAxes, z: BoxRelation): BoxRelation {
        val xy = p.take(2)
        return when {
            z == BoxRelation.OUTSIDE || sweep.all { charge(); separated(it, xy) } -> BoxRelation.OUTSIDE
            angle == 0.0 && z == BoxRelation.INSIDE && contains(xy) -> BoxRelation.INSIDE
            angle == 0.0 && parts.all { part ->
                charge()
                separated(part.bounds, xy) || part.polygon?.let { outsideEdge(it, xy, charge) } == true
            } -> BoxRelation.OUTSIDE
            else -> BoxRelation.UNKNOWN
        }
    }
    // For a straight prism the XY section is the same at every
    // interior height. Equality at either end is safe only on the
    // final open probe, never on the faces used to witness a sliver.
    val extent = if (angle == 0.0) IdealCylinderHeight.of(height, centered) else null
    val cap = extent?.let {
        { p: VolumeAxes, probe: IdealCapProbe, open: Boolean ->
            probe.classify(it, open) { z -> relation(p, z) }
        }
    }
    val prism = if (angle == 0.0) parts.singleOrNull()?.polygon?.let {
        IdealPrismMotion(it, low, high, charge)
    } else null
    return VolumePrimitive(outer, movingCap = cap, prism = prism) { p -> relation(p, slab(p[2], low, high, 0.0)) }
}
