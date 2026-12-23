package org.usvm.openscad

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import org.usvm.approximation.RealInterval
import kotlin.math.abs
import kotlin.math.max

/** Universal classifications over every point of a fixed spatial probe and every parameter in the current box. */
internal enum class BoxRelation { INSIDE, OUTSIDE, UNKNOWN }

internal data class GeometryBox(
    val axes: List<RealInterval>,
    val translationMagnitude: Double = 0.0,
    val distortion: Double = 1.0,
)

/** Positive-volume subsets of a probe for checking partial overlap. */
internal fun faceStrips(box: GeometryBox): Sequence<GeometryBox> = sequence {
    if (box.axes.any { it.lower >= it.upper }) return@sequence
    // Try Z first to reuse the exact XY key of a cached extrusion section.
    // Stay off the extreme face: it can coincide with the physical cap.
    for (index in box.axes.indices.reversed()) {
        val axis = box.axes[index]
        val width = (axis.upper - axis.lower) / 4
        val left = axis.lower + width
        val right = axis.upper - width
        val start = axis.lower + width / 4
        val end = axis.upper - width / 4
        if (axis.lower <= start && start < left && left < right && right < end && end <= axis.upper) {
            for (strip in listOf(RealInterval(start, left), RealInterval(right, end))) {
                yield(box.copy(axes = box.axes.toMutableList().apply { set(index, strip) }))
            }
        }
    }
}

private val zero = RealInterval(0.0, 0.0)
private val one = RealInterval(1.0, 1.0)
private val two = RealInterval(2.0, 2.0)

/* Work in ordinary part coordinates. This guard excludes float32 overflow, tiny facets and large/cancelling
 * offsets. Within 4096 model units a float32 ulp is at most 2^-11. Allow 16 such ulps for native vertex
 * conversion and snapping on the OpenSCAD 2021.01 CGAL grid. Carry this slack through every translation. */
private const val coordinateLimit = 4096.0
private const val vertexSlack = 1.0 / 128.0
internal const val minGuardedCylinderHeight = 4 * vertexSlack
private fun magnitude(x: RealInterval) = max(abs(x.lower), abs(x.upper))
private fun unsupported(detail: String): Nothing = unsupportedGeometry("Continuous geometry: $detail")
private fun real(value: Any?): RealInterval {
    val x = intervalBoundsOrNull(value) ?: (value as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { RealInterval(it, it) }
        ?: unsupported("expected a finite numeric dimension")
    if (magnitude(x) > coordinateLimit) unsupported("coordinate exceeds $coordinateLimit model units")
    return x
}

private fun vector(value: Any?): List<RealInterval> {
    val axes = value as? List<*> ?: unsupported("expected a 3D vector")
    if (axes.size != 3) unsupported("expected a 3D vector")
    return axes.map(::real)
}

internal fun unionRelations(parts: List<BoxRelation>): BoxRelation = when {
    parts.any { it == BoxRelation.INSIDE } -> BoxRelation.INSIDE
    parts.all { it == BoxRelation.OUTSIDE } -> BoxRelation.OUTSIDE
    else -> BoxRelation.UNKNOWN
}

private fun Map<String, Any?>.centered(): Boolean =
    if ("center" in this) this["center"] as? Boolean ?: unsupported("expected Boolean center") else false

private fun span(size: RealInterval, centered: Boolean): Pair<RealInterval, RealInterval> =
    if (centered) (-(size / two) to size / two) else (zero to size)

internal fun slab(
    probe: RealInterval, lo: RealInterval, hi: RealInterval, slack: Double = vertexSlack,
): BoxRelation = when {
    probe.lower > lo.upper + slack && probe.upper < hi.lower - slack -> BoxRelation.INSIDE
    probe.upper < lo.lower - slack || probe.lower > hi.upper + slack -> BoxRelation.OUTSIDE
    else -> BoxRelation.UNKNOWN
}

internal fun intersectRelations(parts: List<BoxRelation>): BoxRelation = when {
    parts.isEmpty() || parts.any { it == BoxRelation.OUTSIDE } -> BoxRelation.OUTSIDE
    parts.all { it == BoxRelation.INSIDE } -> BoxRelation.INSIDE
    else -> BoxRelation.UNKNOWN
}

private fun cubeSpans(args: Map<String, Any?>): List<Pair<RealInterval, RealInterval>> {
    val size = args.getOrDefault("size", 1)
    val axes = if (size is List<*>) vector(size) else List(3) { real(size) }
    if (axes.any { it.lower <= 4 * vertexSlack }) unsupported("cube dimension is nonpositive or too small for the vertex guard")
    val centered = args.centered()
    return axes.map { span(it, centered) }
}

// As in SolidZBounds, cap coordinates within 64 units need less than 0.0005
// padding. Charge it again at every translation. Never tighten XY or transformed axes.
private const val capSlack = 0.0005

internal fun translatedCapProbe(z: RealInterval, offset: Any?): RealInterval =
    (z - vector(offset)[2]) + RealInterval(-capSlack, capSlack)

private fun cubeRelation(args: Map<String, Any?>, probe: GeometryBox, capZ: RealInterval?): BoxRelation {
    val spans = cubeSpans(args)
    val small = spans.all { (lo, hi) -> probe.translationMagnitude + maxOf(magnitude(lo), magnitude(hi)) <= 64.0 }
    return intersectRelations(spans.mapIndexed { i, (lo, hi) ->
        if (i == 2 && small && capZ != null) slab(capZ, lo, hi, capSlack) else slab(probe.axes[i], lo, hi)
    })
}

private data class CylinderDimensions(
    val h: RealInterval, val fn: Double, val bottom: RealInterval, val top: RealInterval, val radius: RealInterval,
    val empty: Boolean = false,
)

private fun cylinderDimensions(
    args: Map<String, Any?>, travel: Double?, clear: () -> Boolean = { true }, allowEmpty: Boolean = false,
    ideal: Boolean = false,
): CylinderDimensions {
    val h = real(args.getOrDefault("h", 1))
    val fn = (args["\$fn"] as? Number)?.toDouble()
    if (fn == null || fn !in 3.0..256.0 || fn != Math.rint(fn))
        unsupported("cylinder requires fixed integer \$fn in [3,256]")
    for (key in listOf("\$fa", "\$fs")) {
        if (key in args && (args[key] as? Number)?.toDouble()?.let { it.isFinite() && it >= 0.01 } != true)
            unsupported("unsupported cylinder $key")
    }
    val keys = args.keys.intersect(setOf("r", "d", "r1", "r2", "d1", "d2"))
    val (bottom, top) = when (keys) {
        emptySet<String>() -> one to one
        setOf("r") -> real(args["r"]).let { it to it }
        setOf("d") -> (real(args["d"]) / two).let { it to it }
        setOf("r1", "r2") -> real(args["r1"]) to real(args["r2"])
        setOf("d1", "d2") -> real(args["d1"]) / two to real(args["d2"]) / two
        else -> unsupported("ambiguous or incomplete radius arguments")
    }
    val radius = RealInterval(minOf(bottom.lower, top.lower), maxOf(bottom.upper, top.upper))
    // OpenSCAD 2021.01 emits an empty cylinder for these inputs. Test d before outward
    // division by two. Never infer emptiness from only one zero end or a sign change.
    // In a Minkowski sum an empty operand may be dropped: this rule is for probes only.
    if (allowEmpty && (h.upper <= 0 && radius.lower > 0 ||
            h.lower > 0 && keys.size == 1 && keys.single() in setOf("r", "d") &&
                real(args[keys.single()]).let { it.lower == 0.0 && it.upper == 0.0 })) {
        return CylinderDimensions(h, fn, bottom, top, radius, empty = true)
    }
    // Keep each end edge 2*r*sin(pi/n) longer than 16 vertex guards.
    // Concavity on [0, pi/4] gives sin(pi/n) >= 2*sqrt(2)/n for n >= 4.
    // For triangles use the weaker bound 2/n on [0, pi/2].
    // In compact finite models the whole vertex path stays within 512 units:
    // rotations preserve length and sqrt(3) * 256 < 512. Here 16 float32 ulps
    // fit in 2^-10. Only relax the minimum facet size, not probe clearances.
    val factor = facetGuardFactor(fn)
    if (!ideal && h.lower <= minGuardedCylinderHeight || radius.lower <= factor * vertexSlack &&
        (travel == null || travel + maxOf(h.upper, radius.upper) > 256.0 ||
            radius.lower <= factor / 1024 || !clear()))
        unsupported("cylinder too thin for the native facet and vertex guard")
    return CylinderDimensions(h, fn, bottom, top, radius)
}

private fun cylinderArguments(labels: List<*>, values: List<*>) =
    geometryArguments(labels, values, listOf("h", "r1", "r2", "center"),
        setOf("r", "d", "d1", "d2", "\$fn", "\$fa", "\$fs"))

private fun facetGuardFactor(fn: Double) = (if (fn >= 4) 3 else 4) * fn

// Preserve the guarded treatment of disappearing cylinders. An automatic
// fragment count can use the ideal disk bounds but not the guarded classifier.
internal fun hasMovingCylinderCap(node: BoundsNode, automaticOnly: Boolean = false): Boolean {
    val args = cylinderArguments(node.labels, node.values)
    val height = args["h"] as? AffineValue ?: return false
    if (height.bounds.lower <= minGuardedCylinderHeight) return false
    if (listOf("r1", "r2", "d1", "d2").any { args[it] != null }) return false
    return !automaticOnly || "\$fn" !in args || (args["\$fn"] as? Number)?.toDouble() == 0.0
}

// An ideal prism does not need the native minimum edge length. Preserve
// the old treatment of vanishing heights, cones and tiny-radius cylinders.
internal fun needsIdealFacets(node: BoundsNode, vertexTest: Boolean = false): Boolean {
    val args = cylinderArguments(node.labels, node.values)
    val fn = (args["\$fn"] as? Number)?.toDouble() ?: return false
    if (fn !in 3.0..256.0 || fn != Math.rint(fn)) return false
    val radius = when (args.keys.intersect(setOf("r", "d", "r1", "r2", "d1", "d2"))) {
        setOf("r") -> real(args["r"])
        setOf("d") -> real(args["d"]) / two
        else -> return false
    }
    val eligible = if (vertexTest) fn.toInt() % 4 == 0 else radius.lower <= facetGuardFactor(fn) * vertexSlack
    return eligible && radius.lower >= 0.001 &&
        real(args.getOrDefault("h", 1)).lower > minGuardedCylinderHeight
}

/**
 * Find a fixed positive-volume part of the probe covered for every parameter.
 * A thin web may lie between the six face strips. Collect possible locations
 * from the caps of the operands, including subtractive tools. These locations
 * are hints only: each candidate must pass the ordinary guarded classifier
 * for the *whole* selected CSG. No failed attempt proves disjointness.
 */
internal fun overlapsByStrips(
    box: GeometryBox, remaining: Int, tree: () -> List<BoundsNode>?, relationAt: (GeometryBox) -> BoxRelation,
): Boolean {
    if (box.axes.any { it.lower >= it.upper }) return false
    var budget = remaining
    for (strip in faceStrips(box)) {
        if (budget-- <= 0) return false
        if (relationAt(strip) == BoxRelation.INSIDE) return true
    }
    // Reserve one traversal for obtaining the tree before attempting new strips.
    if (budget < 2) return false
    val roots = tree() ?: return false
    budget--
    val cuts = box.axes.map { sortedSetOf(it.lower, it.upper) }
    fun collect(node: BoundsNode, offset: List<RealInterval>) {
        fun add(axis: Int, ends: Pair<RealInterval, RealInterval>) {
            val span = box.axes[axis]
            for (end in listOf(ends.first, ends.second)) {
                val plane = offset[axis] + end
                for (p in listOf(plane.lower, plane.upper)) {
                    // Bound the work even on large CSGs to 15 extra strips per axis.
                    if (cuts[axis].size < 16 && p > span.lower && p < span.upper) cuts[axis].add(p)
                }
            }
        }
        when (node.operator) {
            "cube" -> cubeSpans(geometryArguments(node.labels, node.values, listOf("size", "center")))
                .forEachIndexed(::add)
            "cylinder" -> {
                val args = cylinderArguments(node.labels, node.values)
                add(2, span(real(args.getOrDefault("h", 1)), args.centered()))
            }
            "translate" -> {
                val shift = vector(geometryArguments(node.labels, node.values, listOf("v"))["v"])
                val moved = offset.indices.map { offset[it] + shift[it] }
                node.children.forEach { collect(it, moved) }
            }
            "union", "difference", "intersection" -> node.children.forEach { collect(it, offset) }
        }
    }
    roots.forEach { collect(it, listOf(zero, zero, zero)) }
    val candidates = List(3) { mutableListOf<RealInterval>() }
    for (axis in cuts.indices.reversed()) {
        if (cuts[axis].size <= 2) continue
        for ((lo, hi) in cuts[axis].zipWithNext()) {
            // Keep the middle quarter away from both caps. Reject rounded
            // endpoints and zero thickness even on subnormal input boxes.
            val margin = (hi - lo) * 0.375
            val a = lo + margin
            val b = hi - margin
            if (!(lo < a && a < b && b < hi)) continue
            if (budget-- <= 0) return false
            val range = RealInterval(a, b)
            val strip = box.copy(axes = box.axes.toMutableList().apply { set(axis, range) })
            when (relationAt(strip)) {
                BoxRelation.INSIDE -> return true
                BoxRelation.UNKNOWN -> candidates[axis].add(range)
                BoxRelation.OUTSIDE -> Unit
            }
        }
    }
    // A small web may miss all six face strips and fill no complete cross-section.
    // Intersect undecided strips from different axes. Every resulting box is a
    // positive-volume subset of the original probe. Reclassify the entire solid:
    // membership in the separate projections would not prove a common point.
    if (candidates.count { it.isNotEmpty() } < 2) return false
    budget = minOf(budget, 64)
    for ((i, ranges) in candidates.withIndex()) {
        if (ranges.isEmpty()) ranges.add(box.axes[i])
        ranges.sortByDescending { it.upper - it.lower }
    }
    for (z in candidates[2]) for (y in candidates[1]) for (x in candidates[0]) {
        if (budget-- <= 0) return false
        if (relationAt(box.copy(axes = listOf(x, y, z))) == BoxRelation.INSIDE) return true
    }
    return false
}

internal fun cylinderEnvelope(labels: List<*>, values: List<*>, compact: Boolean): List<RealInterval> {
    val args = cylinderArguments(labels, values)
    // On a probe the classifier checks the actual path length separately.
    val dimensions = cylinderDimensions(args, if (compact) 0.0 else null)
    val radial = dimensions.radius.upper
    val (lo, hi) = span(dimensions.h, args.centered())
    return listOf(RealInterval(-radial, radial), RealInterval(-radial, radial), RealInterval(lo.lower, hi.upper))
}

private fun cylinderRelation(
    args: Map<String, Any?>, probe: GeometryBox, compact: (() -> Boolean)?, allowEmpty: Boolean,
    capZ: RealInterval?, ideal: Boolean,
): BoxRelation {
    val travel = probe.translationMagnitude.takeIf { compact != null && probe.distortion == 1.0 }
    val centered = args.centered()
    val dimensions = cylinderDimensions(args, travel, compact ?: { false }, allowEmpty, ideal)
    if (dimensions.empty) return BoxRelation.OUTSIDE
    val (h, fn, bottom, top, radius) = dimensions
    // Ideal CSG alone can enclose a disappearing primitive without assuming
    // that a mesh with nearly coincident rings is valid. No interior claim
    // follows from this envelope, even when the probe straddles the axis.
    if (ideal && h.lower <= minGuardedCylinderHeight) {
        val (base, cap) = span(RealInterval(0.0, h.upper), centered)
        val axis = probe.axes[2]
        return if (axis.lower > cap.upper || axis.upper < base.lower) BoxRelation.OUTSIDE else BoxRelation.UNKNOWN
    }
    val (lo, hi) = span(h, centered)
    val small = probe.translationMagnitude + maxOf(h.upper, radius.upper) <= 64.0 && radius.lower > fn * 0.03125
    val z = if (small && capZ != null) slab(capZ, lo, hi, capSlack) else slab(probe.axes[2], lo, hi)
    // Every regular n-gon contains the disk r*cos(pi/n). Rational lower bounds avoid depending
    // on the phase or on transcendental rounding. Its outer square contains every vertex.
    val innerFactor = when {
        fn >= 8 -> 0.90
        fn >= 4 -> 0.70
        else -> 0.49
    }
    val xy = probe.axes.take(2)
    val radial = when {
        xy.any { it.lower > radius.upper + vertexSlack || it.upper < -radius.upper - vertexSlack } -> BoxRelation.OUTSIDE
        StrictMath.hypot(magnitude(xy[0]), magnitude(xy[1])) < radius.lower * innerFactor - 2 * vertexSlack -> BoxRelation.INSIDE
        else -> BoxRelation.UNKNOWN
    }
    if (z == BoxRelation.OUTSIDE || radial != BoxRelation.UNKNOWN) return intersectRelations(listOf(z, radial))

    // A wide probe may miss the polygon along a box axis without lying
    // beyond any single facet. +X was covered by the outer square above.
    // The bound includes both end rings, so it also encloses a taper.
    val guard = 3 * vertexSlack
    val (minX, maxY) = radialExtrema(radius, fn.toInt())
    if (xy[0].upper < minX.lower - guard || xy[1].lower > maxY.upper + guard || xy[1].upper < -maxY.upper - guard)
        return BoxRelation.OUTSIDE

    // Enlarge Z before normalizing: a small vertex shift can change the
    // cross-section substantially on a steep wall. For a centered body,
    // z/h + 1/2 avoids treating the base and the height as independent.
    val t = (probe.axes[2] + RealInterval(-vertexSlack, vertexSlack)) / h +
        (if (args.centered()) one / two else zero)
    fun radiusAt(value: Double): RealInterval {
        val v = RealInterval(value, value)
        return (one - v) * bottom + v * top
    }
    // Each possible radius is affine in t, so its extrema occur at the ends.
    val first = radiusAt(t.lower.coerceIn(0.0, 1.0))
    val last = radiusAt(t.upper.coerceIn(0.0, 1.0))
    val apothem = StrictMath.cos(Math.PI / fn)
    val (minSupport, maxSupport) = longitudeSupports(xy[0], xy[1], fn.toInt())
    return when {
        minSupport > apothem * maxOf(first.upper, last.upper) + guard -> BoxRelation.OUTSIDE
        z == BoxRelation.INSIDE && maxSupport < apothem * minOf(first.lower, last.lower) - guard -> BoxRelation.INSIDE
        else -> BoxRelation.UNKNOWN
    }
}

/** A box plus a polygonal prism is the product of a planar polygon sum and the sum of Z spans.
 * Its side normals are the union of the two sets of edge normals. A tapered cylinder is sandwiched
 * between two such prisms with the smaller and larger end radii, even for uncertain dimensions. */
internal fun minkowskiPrismRelation(node: BoundsNode, probe: GeometryBox): BoxRelation {
    val convexity = geometryArguments(node.labels, node.values, listOf("convexity")).getOrDefault("convexity", 1)
    val cv = (convexity as? Number)?.toDouble() ?: unsupported("invalid Minkowski convexity")
    if (cv !in 1.0..128.0 || cv != Math.rint(cv)) unsupported("invalid Minkowski convexity")
    if (node.children.size != 2 || node.children.any { it.children.isNotEmpty() } || probe.distortion != 1.0)
        unsupported("Minkowski probe requires two direct solids without scaling")
    val cube = node.children.singleOrNull { it.operator == "cube" } ?: unsupported("expected a Minkowski cube")
    val cylinder = node.children.singleOrNull { it.operator == "cylinder" } ?: unsupported("expected a Minkowski cylinder")
    val box = cubeSpans(geometryArguments(cube.labels, cube.values, listOf("size", "center")))
    val args = cylinderArguments(cylinder.labels, cylinder.values)
    // Account for both summands and all outer translations before applying the compact facet guard.
    val travel = probe.translationMagnitude + box.maxOf { (lo, hi) -> maxOf(magnitude(lo), magnitude(hi)) }
    val (height, facets, _, _, radius) = cylinderDimensions(args, travel)
    if (travel + maxOf(height.upper, radius.upper) > 256.0) unsupported("Minkowski sum exceeds compact coordinate range")
    val (bottom, top) = span(height, args.centered())
    // Each support adds two operands, followed by the aggregate operation and export.
    // Five coordinate guards cover the projected error as well as fixed-angle rounding.
    val guard = 5 * vertexSlack
    val z = slab(probe.axes[2] + RealInterval(-4 * vertexSlack, 4 * vertexSlack),
        box[2].first + bottom, box[2].second + top)
    if (z == BoxRelation.OUTSIDE) return z

    var inside = z == BoxRelation.INSIDE
    fun separates(nx: Double, ny: Double, cylinderSupport: RealInterval): Boolean {
        val x = if (nx < 0) box[0].first else box[0].second
        val y = if (ny < 0) box[1].first else box[1].second
        val minSupport = low(nx, x) + low(ny, y) + cylinderSupport.lower
        val maxSupport = high(nx, x) + high(ny, y) + cylinderSupport.upper
        if (high(nx, probe.axes[0]) + high(ny, probe.axes[1]) >= minSupport - guard) inside = false
        return low(nx, probe.axes[0]) + low(ny, probe.axes[1]) > maxSupport + guard
    }
    val (west, north) = radialExtrema(radius, facets.toInt())
    if (separates(1.0, 0.0, radius) || separates(-1.0, 0.0, -west) ||
        separates(0.0, 1.0, north) || separates(0.0, -1.0, north)) return BoxRelation.OUTSIDE
    val apothem = StrictMath.cos(Math.PI / facets)
    val support = radius * RealInterval(apothem, apothem)
    for (i in 0 until facets.toInt()) {
        val angle = (2 * i + 1) * Math.PI / facets
        if (separates(StrictMath.cos(angle), StrictMath.sin(angle), support)) return BoxRelation.OUTSIDE
    }
    return if (inside) BoxRelation.INSIDE else BoxRelation.UNKNOWN
}

private fun low(k: Double, axis: RealInterval) = k * if (k < 0) axis.upper else axis.lower
private fun high(k: Double, axis: RealInterval) = k * if (k < 0) axis.lower else axis.upper

// Strongest separating and containing tests over all polygon edge normals.
private fun longitudeSupports(x: RealInterval, y: RealInterval, n: Int): Pair<Double, Double> {
    var minSupport = Double.NEGATIVE_INFINITY
    var maxSupport = Double.NEGATIVE_INFINITY
    for (j in 0 until n) {
        val longitude = (2 * j + 1) * Math.PI / n
        val dx = StrictMath.cos(longitude)
        val dy = StrictMath.sin(longitude)
        minSupport = maxOf(minSupport, low(dx, x) + low(dy, y))
        maxSupport = maxOf(maxSupport, high(dx, x) + high(dy, y))
    }
    return minSupport to maxSupport
}

/** Test the supporting planes of the tessellation from OpenSCAD 2021.01.
 * At longitude bisector lambda the support of ring phi is a*r*sin(phi).
 * The plane between adjacent rings therefore has support a*r*cos(pi/(2m)):
 * substituting either ring into its normal gives a*r*cos(phi-theta).
 * A separating face suffices for OUTSIDE; other separating axes are optional.
 */
private fun sphereRelation(sphere: FacetedSphere, probe: GeometryBox): BoxRelation {
    val (x, y, z) = probe.axes
    val (r, n) = sphere
    val m = sphere.rings
    val c = sphere.pole
    val a = StrictMath.cos(Math.PI / n)
    // The normals have length <= 1. Three coordinate guards dominate the
    // displacement of every triangle and the fixed-angle evaluation error.
    val guard = 3 * vertexSlack
    if (z.lower > c * r.upper + guard || -z.upper > c * r.upper + guard) return BoxRelation.OUTSIDE
    var contained = magnitude(z) < c * r.lower - guard

    val (minSupport, maxSupport) = longitudeSupports(x, y, n)
    for (k in 1 until m) {
        val theta = k * Math.PI / m
        val radial = StrictMath.sin(theta)
        val dz = a * StrictMath.cos(theta)
        if (radial * minSupport + low(dz, z) > a * c * r.upper + guard) return BoxRelation.OUTSIDE
        if (radial * maxSupport + high(dz, z) >= a * c * r.lower - guard) contained = false
    }
    return if (contained) BoxRelation.INSIDE else BoxRelation.UNKNOWN
}

/** An untwisted, unscaled extrusion is the product of a fixed planar section and a Z interval. */
internal fun extrusionRelation(labels: List<*>, values: List<*>, probe: GeometryBox,
                              classifySection: (List<RealInterval>) -> BoxRelation): BoxRelation {
    val args = geometryArguments(labels, values, listOf("height"), setOf("center", "convexity", "twist", "slices",
        "scale", "\$fn", "\$fa", "\$fs"))
    val height = real(args.getOrDefault("height", 100))
    if (height.lower <= 4 * vertexSlack) unsupported("linear_extrude height too small for the vertex guard")
    fun number(value: Any?) = (value as? Number)?.toDouble()
    val scale = args.getOrDefault("scale", 1)
    if (number(scale) != 1.0 && !(scale is List<*> && scale.size == 2 && scale.all { number(it) == 1.0 }))
        unsupported("linear_extrude requires unit scale")
    if (number(args.getOrDefault("twist", 0)) != 0.0 || number(args.getOrDefault("slices", 1)) != 1.0)
        unsupported("linear_extrude requires zero twist and a single slice")
    for (label in listOf("convexity", "\$fn", "\$fa", "\$fs")) {
        if (label in args && number(args[label])?.let { it.isFinite() && it >= 0.0 } != true)
            unsupported("invalid or variable linear_extrude $label")
    }
    val (lo, hi) = span(height, args.centered())
    // Validate the profile even when the Z range alone separates the probe. A native
    // diagnostic (such as an unreadable DXF) must keep the check inconclusive.
    val guardedXY = probe.axes.take(2).map { it + RealInterval(-vertexSlack, vertexSlack) }
    return intersectRelations(listOf(slab(probe.axes[2], lo, hi), classifySection(guardedXY)))
}

/** OpenSCAD applies Euler rotations in X, Y, Z order. A quarter turn
 * preserves axis alignment, so pulling back a box requires no hull. */
internal class QuarterTurns private constructor(private val turns: List<Int>) {
    companion object {
        fun parse(labels: List<*>, values: List<*>): QuarterTurns? {
            if (labels.size != 1 || values.size != 1 || (labels[0] != null && labels[0] != "a")) return null
            val angles = when (val angle = values[0]) {
                is Number -> listOf(0, 0, angle)
                is List<*> -> angle.takeIf { it.size <= 3 } ?: return null
                else -> return null
            }
            return QuarterTurns(angles.map {
                val degrees = (it as? Number)?.toDouble() ?: return null
                if (abs(degrees) > coordinateLimit || degrees % 90.0 != 0.0) return null
                Math.floorMod((degrees / 90.0).toInt(), 4)
            })
        }
    }

    fun <T> apply(input: List<T>, inverse: Boolean, negate: (T) -> T): List<T> {
        val axes = input.toMutableList()
        for (axis in if (inverse) turns.indices.reversed() else turns.indices) {
            val i = (axis + 1) % 3
            val j = (axis + 2) % 3
            repeat(if (inverse) (4 - turns[axis]) % 4 else turns[axis]) {
                val old = axes[i]
                axes[i] = negate(axes[j])
                axes[j] = old
            }
        }
        return axes
    }
}

private fun inverseRotation(labels: List<*>, values: List<*>, probe: GeometryBox): GeometryBox {
    val rotation = QuarterTurns.parse(labels, values)
        ?: return inverseTransform("rotate", labels, values, probe, coordinateLimit, vertexSlack, ::real)
    val axes = rotation.apply(probe.axes, inverse = true) { -it }
    val guard = RealInterval(-vertexSlack, vertexSlack)
    return probe.copy(axes = axes.map { it + guard })
}

/** Interpret a CSG node with the same ordered children as the native renderer. */
internal fun classifyGeometry(
    name: String, labels: List<*>, values: List<*>, children: Int, probe: GeometryBox,
    compact: (() -> Boolean)? = null, allowEmptyCylinder: Boolean = false, capZ: RealInterval? = null,
    ideal: Boolean = false,
    classifyChild: (Int, GeometryBox) -> BoxRelation,
): BoxRelation {
    if (name == "sphere") {
        if (children != 0) unsupported("unexpected sphere children")
        val sphere = facetedSphere(labels, values, probe.translationMagnitude)
            ?: unsupported("sphere requires a supported radius and fixed integer fragment count")
        return sphereRelation(sphere, probe)
    }
    if (name == "cube" || name == "cylinder") {
        if (children != 0) unsupported("unexpected primitive children")
        return if (name == "cube") cubeRelation(geometryArguments(labels, values, listOf("size", "center")), probe, capZ)
        else cylinderRelation(cylinderArguments(labels, values), probe, compact, allowEmptyCylinder, capZ, ideal)
    }
    val local = when (name) {
        "rotate" -> inverseRotation(labels, values, probe)
        "scale", "mirror", "color", "multmatrix" -> {
            // 2021.01 ignores the named argument a. Accept an explicit default
            // opacity only, while still checking the color itself and all children.
            val names = if (compact != null && name == "color" && labels.size == 2 &&
                labels.last() == "a" && (values.last() as? Number)?.toDouble() == 1.0
            ) listOf(labels.first(), "alpha") else labels
            inverseTransform(name, names, values, probe, coordinateLimit, vertexSlack, ::real)
        }
        "translate" -> {
            val args = geometryArguments(labels, values, listOf("v"))
            val v = args["v"]
            val offset = if (compact != null && v is List<*> && v.size == 2) v.map(::real) + zero else vector(v)
            val travel = probe.translationMagnitude + offset.maxOf(::magnitude)
            if (travel > coordinateLimit) unsupported("combined translation exceeds $coordinateLimit model units")
            GeometryBox(probe.axes.zip(offset).map { (axis, shift) ->
                (axis - shift) + RealInterval(-vertexSlack, vertexSlack)
            }, travel, probe.distortion)
        }
        "union", "intersection", "difference" -> {
            if (labels.isNotEmpty()) unsupported("unexpected Boolean operator arguments")
            probe
        }
        else -> unsupported("unsupported operator $name")
    }
    val parts = (0 until children).map { classifyChild(it, local) }
    return when (name) {
        "intersection" -> intersectRelations(parts)
        "difference" -> when {
            parts.isEmpty() || parts.first() == BoxRelation.OUTSIDE || parts.drop(1).any { it == BoxRelation.INSIDE } -> BoxRelation.OUTSIDE
            parts.first() == BoxRelation.INSIDE && parts.drop(1).all { it == BoxRelation.OUTSIDE } -> BoxRelation.INSIDE
            else -> BoxRelation.UNKNOWN
        }
        else -> unionRelations(parts)
    }
}

internal sealed interface IntervalGeometryCheck {
    data class Probe(val box: GeometryBox, val required: BoxRelation, val partialOverlap: Boolean = false) : IntervalGeometryCheck
    data class AxisBounds(val axis: Int, val min: Double?, val max: Double?, val tolerance: Double) : IntervalGeometryCheck {
        /** Each interval encloses the attained extremum for every configuration on this path. */
        fun check(extrema: Pair<RealInterval, RealInterval>): Boolean {
            fun agrees(actual: RealInterval, expected: Double?): Boolean? {
                if (expected == null) return true
                // Match the binary64 subtraction used by the native bounds predicate. Its absolute
                // value is monotone on either side of expected, including at a rounded threshold.
                val loError = abs(actual.lower - expected)
                val hiError = abs(actual.upper - expected)
                if (maxOf(loError, hiError) <= tolerance) return true
                if (expected !in actual.lower..actual.upper && minOf(loError, hiError) > tolerance) return false
                return null
            }
            val low = agrees(extrema.first, min)
            val high = agrees(extrema.second, max)
            if (low == false || high == false) return false
            if (low == null || high == null) throw IntervalRefinement("Bounds on axis $axis overlap the contract tolerance")
            return true
        }
    }
}

/** Read the tokens before constructing geometry checks. A JSON object tree would silently
 * discard duplicate keys, changing the contract compared with the native kernel. */
internal fun intervalGeometryChecks(contract: String, dimension: Int = 3): List<IntervalGeometryCheck> {
    // Only a standalone ideal CSG probe selects two coordinates. All
    // analytical checks for native geometry still require three.
    require(dimension in 2..3)
    val checks = mutableListOf<IntervalGeometryCheck>()
    val reader = JsonReader(StringReader(contract)).apply { strictness = Strictness.STRICT }

    fun expect(token: JsonToken) {
        if (reader.peek() != token) unsupported("invalid geometry query: expected $token")
    }

    fun coordinates(): List<Double?> {
        expect(JsonToken.BEGIN_ARRAY)
        reader.beginArray()
        val axes = List(dimension) {
            if (reader.peek() == JsonToken.NULL) {
                reader.nextNull()
                null
            } else {
                expect(JsonToken.NUMBER)
                reader.nextString().toDoubleOrNull()?.takeIf { it.isFinite() && abs(it) <= coordinateLimit }
                    ?: unsupported("query coordinate out of range")
            }
        }
        expect(JsonToken.END_ARRAY)
        reader.endArray()
        return axes
    }

    fun readQuery(depth: Int) {
        if (depth > 64) unsupported("geometry query is too deeply nested")
        expect(JsonToken.BEGIN_OBJECT)
        reader.beginObject()
        val fields = mutableSetOf<String>()
        var kind: String? = null
        var low = emptyList<Double?>()
        var high = emptyList<Double?>()
        var tolerance = 0.0
        while (reader.hasNext()) {
            val key = reader.nextName()
            if (!fields.add(key)) unsupported("duplicate geometry query field $key")
            when (key) {
                "kind" -> {
                    expect(JsonToken.STRING)
                    kind = reader.nextString()
                }
                "min" -> low = coordinates()
                "max" -> high = coordinates()
                "tolerance" -> {
                    expect(JsonToken.NUMBER)
                    tolerance = reader.nextString().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
                        ?: unsupported("expected a nonnegative bounds tolerance")
                }
                "checks" -> {
                    expect(JsonToken.BEGIN_ARRAY)
                    reader.beginArray()
                    if (!reader.hasNext()) unsupported("empty compound geometry query")
                    while (reader.hasNext()) readQuery(depth + 1)
                    reader.endArray()
                }
                else -> unsupported("unknown geometry query field $key")
            }
        }
        reader.endObject()
        if (dimension == 2 && (kind == "all" || kind == "bounds")) unsupported("expected one planar probe")
        if (kind == "all") {
            if (fields != setOf("kind", "checks")) unsupported("invalid compound geometry query")
            return
        }
        if (kind == "bounds") {
            if (fields - "tolerance" != setOf("kind", "min", "max")) unsupported("invalid bounds fields")
            if (low.all { it == null } && high.all { it == null }) unsupported("bounds require a coordinate")
            for (axis in low.indices) {
                val lo = low[axis]
                val hi = high[axis]
                if (lo == null && hi == null) continue
                if (lo != null && hi != null && lo > hi) unsupported("reversed bounds")
                checks.add(IntervalGeometryCheck.AxisBounds(axis, lo, hi, tolerance))
            }
            return
        }
        if (fields != setOf("kind", "min", "max")) unsupported("invalid geometry box query")
        val required = when (kind) {
            "contains_box", "intersects_box" -> BoxRelation.INSIDE
            "disjoint_box" -> BoxRelation.OUTSIDE
            else -> unsupported("expected disjoint_box, contains_box, intersects_box or all")
        }
        val axes = low.zip(high).map { (a, b) ->
            if (a == null || b == null || a >= b) unsupported("probe must have positive side lengths")
            RealInterval(a, b)
        }
        checks.add(IntervalGeometryCheck.Probe(GeometryBox(axes), required, kind == "intersects_box"))
    }

    try {
        reader.use {
            readQuery(0)
            expect(JsonToken.END_DOCUMENT)
        }
    } catch (_: IOException) {
        unsupported("invalid geometry query JSON")
    }
    // Validate the entire document before any proof, including leaves following a failed check.
    return checks
}
