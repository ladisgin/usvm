package org.usvm.openscad

import org.usvm.approximation.RealInterval

private val fragments = setOf("\$fn", "\$fa", "\$fs")
private val zero = RealInterval(0.0, 0.0)
private val half = RealInterval(.5, .5)

private fun span(points: List<VolumeAxes>, i: Int) =
    RealInterval(points.minOf { it[i].lower }, points.maxOf { it[i].upper })

// A cubic lies in its control hull, an arc in its enclosing box. These
// convex sets include every chord between samples. To the left of a probe, net crossings
// of a leftward ray depend only on the two endpoints, even at a turn.
private class SvgEdge(private val points: List<VolumeAxes>) {
    val a = points.first()
    val b = points.last()
    val x = span(points, 0)
    val y = span(points, 1)

    fun crossings(px: RealInterval, py: RealInterval, charge: () -> Unit): Int? {
        if (y.upper < py.lower || y.lower > py.upper || x.lower > px.upper) return 0
        val left = x.upper < px.lower
        val cross = if (left) null else {
            // Only contract a curve to its chord when the entire enclosure
            // misses the box. A separating axis is the chord normal.
            val dx = b[0] - a[0]
            val dy = b[1] - a[1]
            fun project(x: RealInterval, y: RealInterval) = dx * (y - a[1]) - dy * (x - a[0])
            val probe = project(px, py)
            if (probe.lower <= 0 && probe.upper >= 0) return null
            for (i in 1 until points.lastIndex) {
                charge()
                val control = project(points[i][0], points[i][1])
                if (probe.lower > 0 && control.upper >= probe.lower ||
                    probe.upper < 0 && control.lower <= probe.upper) return null
            }
            probe
        }
        // Use the same half-open convention at the lower Y of the
        // (possibly enlarged) probe for every segment of the contour.
        fun above(y: RealInterval): Int? = when {
            y.lower > py.lower -> 1
            y.upper <= py.lower -> 0
            else -> null
        }
        val direction = (above(b[1]) ?: return null) - (above(a[1]) ?: return null)
        return if (cross == null || direction > 0 && cross.upper < 0 || direction < 0 && cross.lower > 0)
            direction else 0
    }
}

/** Scaled SVG contours before meshing, using the 2021.01 Y convention. */
internal class IdealSvgRegion(path: IdealSvgPath, centered: Boolean, private val charge: () -> Unit) {
    private val edges = path.segments.map { charge(); SvgEdge(it) }
    private val ends = path.ends
    private val controls = path.segments.flatten()
    // The true minimum is between the least control and the least endpoint.
    // The dual inequality bounds the maximum. This also encloses centering
    // by the bounds of a sampling that includes each segment's endpoints.
    private val origin = if (!centered) listOf(zero, path.height) else List(2) { i ->
        val extent = span(controls, i)
        val low = RealInterval(extent.lower, edges.minOf { it.a[i].upper })
        val high = RealInterval(edges.maxOf { it.a[i].lower }, extent.upper)
        (low + high) * half
    }
    val bounds = listOf(span(controls, 0) - origin[0], origin[1] - span(controls, 1))

    fun classify(p: VolumeAxes): BoxRelation {
        val x = p[0] + origin[0]
        val y = origin[1] - p[1]
        // In one path, nested contours toggle fill independently of
        // their orientation. Retain the guard on multiply wound loops.
        var inside = false
        var first = 0
        for (end in ends) {
            var winding = 0
            for (i in first until end) {
                charge()
                winding += edges[i].crossings(x, y, charge) ?: return BoxRelation.UNKNOWN
            }
            if (winding !in -1..1) return BoxRelation.UNKNOWN
            if (winding != 0) inside = !inside
            first = end
        }
        return if (inside) BoxRelation.INSIDE else BoxRelation.OUTSIDE
    }
}

/** Shared within one proof, including repeated uses of one embedded asset. */
internal class IdealSvgImports(private val assets: Map<String, ByteArray>, private val charge: () -> Unit) {
    private val regions = mutableMapOf<Pair<String, Boolean>, IdealSvgRegion>()
    private val unsupported = mutableSetOf<String>()

    // Only an unsupported contour is opaque. Always check the arguments
    // and embedded asset, even for another occurrence of the same file.
    fun read(node: BoundsNode): IdealSvgRegion? {
        val args = geometryArguments(node.labels, node.values, listOf("file"), fragments + setOf("center", "convexity"))
        val file = args["file"] as? String ?: rejectVolume("missing SVG file")
        val data = assets[file]?.takeIf { file.endsWith(".svg") && node.children.isEmpty() }
            ?: rejectVolume("expected an embedded SVG in the 2021.01 profile")
        val center = args.getOrDefault("center", false) as? Boolean ?: rejectVolume("expected Boolean SVG center")
        if (file in unsupported) return null
        return regions.getOrPut(file to center) {
            val path = readIdealSvg(data, charge) ?: run {
                unsupported.add(file)
                return null
            }
            IdealSvgRegion(path, center, charge)
        }
    }
}

internal fun checkSvgOffset(n: BoundsNode) {
    val args = geometryArguments(n.labels, n.values, emptyList(), fragments + setOf("delta", "chamfer"))
    val delta = args["delta"]
    val bounds = intervalBoundsOrNull(delta) ?: (delta as? Number)?.toDouble()?.takeIf { it.isFinite() }
        ?.let { RealInterval(it, it) }
    if (bounds == null || bounds.lower < 0 || bounds.upper > 4096 || args.getOrDefault("chamfer", false) !is Boolean)
        rejectVolume("expected a nonnegative SVG offset")
}

/** [seed] guides the search only. A mitered expansion can extend arbitrarily
 * far beyond the original bounds. Only the axial bounds survive unchanged. */
internal class IdealSvgSweep(
    val seed: VolumeAxes, val classify: (VolumeAxes, IdealPrismFrame?, Boolean) -> BoxRelation,
)

internal fun idealSvgSweep(
    n: BoundsNode, svg: IdealSvgRegion, expanded: Boolean,
): IdealSvgSweep? {
    val height = idealExtrusionHeight(n) ?: return null
    val args = geometryArguments(n.labels, n.values, listOf("height"),
        fragments + setOf("center", "convexity", "twist", "slices", "scale"))
    val scale = args.getOrDefault("scale", 1)
    val factors = if (scale is List<*>) scale else listOf(scale, scale)
    if (factors.size != 2 || factors.any { (it as? Number)?.toDouble() != 1.0 } ||
        (args.getOrDefault("twist", 0) as? Number)?.toDouble() != 0.0) return null
    val h = args.getOrDefault("height", 100)
    val size = intervalBoundsOrNull(h) ?: (h as? Number)?.toDouble()?.let { RealInterval(it, it) } ?: return null
    val centered = args["center"] == true
    val low = if (centered) -(size * half) else zero
    val high = if (centered) size * half else size
    val motion = (h as? AffineValue)?.motion
    return IdealSvgSweep(svg.bounds + height) { p, frame, open ->
        // Only the two caps admit contact. Keep the planar test strict,
        // including at holes and along the edge of an expanded mask.
        val axial = slab(p[2], low, high, 0.0)
        val z = if (frame != null && axial == BoxRelation.UNKNOWN)
            frame.extrusion(size, motion, centered, open) else axial
        if (z == BoxRelation.OUTSIDE) BoxRelation.OUTSIDE else when (svg.classify(p)) {
            BoxRelation.INSIDE -> z
            BoxRelation.OUTSIDE -> if (expanded) BoxRelation.UNKNOWN else BoxRelation.OUTSIDE
            BoxRelation.UNKNOWN -> BoxRelation.UNKNOWN
        }
    }
}
