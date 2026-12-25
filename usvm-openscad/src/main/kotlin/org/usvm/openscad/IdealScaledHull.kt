package org.usvm.openscad

import org.usvm.approximation.RealInterval

private fun coordinate(value: Any?): RealInterval? = intervalBoundsOrNull(value) ?:
    (value as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { RealInterval(it, it) }

private fun onlyChild(node: BoundsNode, charge: () -> Unit): BoundsNode? {
    var child = node.children.singleOrNull() ?: return null
    while (child.operator == "union" && child.labels.isEmpty() && child.values.isEmpty()) {
        charge()
        child = child.children.singleOrNull() ?: return null
    }
    return child
}

// A convex hull of circles contains the convex hull of their centres,
// including when the centres vary independently. Keep the X and Y of
// each centre together: a bounding rectangle alone can bridge a void.
private fun hullCenters(hull: BoundsNode, charge: () -> Unit): List<VolumeAxes>? {
    if (hull.operator != "hull" || hull.labels.isNotEmpty() || hull.values.isNotEmpty()) return null
    val centers = mutableListOf<VolumeAxes>()
    fun add(child: BoundsNode): Boolean {
        charge()
        if (child.operator == "union" && child.labels.isEmpty() && child.values.isEmpty())
            return child.children.all(::add)
        if (child.operator != "translate") return false
        val circle = onlyChild(child, charge) ?: return false
        if (circle.operator != "circle" || idealProfileEnvelope(circle, null, charge) == null) return false
        val shift = geometryArguments(child.labels, child.values, listOf("v"))["v"] as? List<*> ?: return false
        if (shift.size != 2) return false
        centers.add(shift.map { coordinate(it) ?: return false })
        return true
    }
    if (!hull.children.all(::add) || centers.size < 4) return null
    return centers
}

/** Strict interior of a convex profile after an inward miter and a
 * twist-free sweep with possibly different X and Y scale factors. */
internal fun scaledHullSweep(n: BoundsNode, outer: VolumeAxes?, charge: () -> Unit): VolumePrimitive? {
    if (n.operator != "linear_extrude" || outer?.size != 3) return null
    val args = sweepArguments(n)
    val scale = args["scale"] as? List<*> ?: return null
    if (scale.size != 2) return null
    val factors = scale.map { coordinate(it)?.takeIf { s -> s.lower > 0.0 } ?: return null }
    val (low, high, angle, rawHeight, centered) = sweepExtent(args) ?: return null
    if (angle != 0.0) return null
    val height = coordinate(rawHeight) ?: return null
    val offset = onlyChild(n, charge) ?: return null
    if (offset.operator != "offset") return null
    val options = geometryArguments(offset.labels, offset.values, listOf("r"),
        setOf("delta", "chamfer", "\$fn", "\$fa", "\$fe", "\$fs"))
    if ("r" in options || options.getOrDefault("chamfer", false) != false) return null
    val delta = coordinate(options["delta"]) ?: return null
    if (delta.upper > 0.0) return null
    val hull = onlyChild(offset, charge) ?: return null
    val centers = hullCenters(hull, charge) ?: return null
    val margin = RealInterval(delta.lower, -delta.lower)
    val one = RealInterval(1.0, 1.0)
    return VolumePrimitive(outer, deferredSeed = true) { p ->
        if (slab(p[2], low, high, 0.0) != BoxRelation.INSIDE) return@VolumePrimitive BoxRelation.UNKNOWN
        val t = if (centered) p[2] / height + RealInterval(.5, .5) else p[2] / height
        val stretch = factors.map { one + t * (it - one) }
        if (stretch.any { it.lower <= 0.0 }) return@VolumePrimitive BoxRelation.UNKNOWN

        // Every outward normal selects one of four sign pairs. If some
        // centre extends strictly beyond both corresponding probe faces,
        // the support of the hull exceeds that of the probe in this
        // direction. Allow a full erosion distance on BOTH axes before
        // scaling: the resulting square contains the required disk.
        val corners = BooleanArray(4)
        for ((x, y) in centers) {
            charge()
            val a = (x + margin) * stretch[0]
            val b = (y + margin) * stretch[1]
            val right = when {
                a.upper < p[0].lower -> 0
                a.lower > p[0].upper -> 1
                else -> continue
            }
            val top = when {
                b.upper < p[1].lower -> 0
                b.lower > p[1].upper -> 2
                else -> continue
            }
            corners[right + top] = true
        }
        if (corners.all { it }) BoxRelation.INSIDE else BoxRelation.UNKNOWN
    }
}
