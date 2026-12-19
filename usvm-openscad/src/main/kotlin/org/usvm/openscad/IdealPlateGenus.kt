package org.usvm.openscad

import org.usvm.approximation.RealInterval

private fun reject(detail: String): Nothing = unsupportedGeometry("Ideal plate genus: $detail")
private val fragments = setOf("\$fn", "\$fa", "\$fs")
private val zero = RealInterval(0.0, 0.0)
private val half = RealInterval(0.5, 0.5)

private fun dimension(value: Any?): RealInterval {
    val v = intervalBoundsOrNull(value) ?: (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
        ?.let { RealInterval(it, it) } ?: reject("numeric argument required")
    if (v.lower < -4096 || v.upper > 4096) reject("argument outside supported range")
    return v
}

private fun BoundsNode.args(names: List<String>, extra: Set<String> = emptySet()): Map<String, Any?> {
    val args = geometryArguments(labels, values, names, extra)
    for (key in fragments) if (key in args) {
        val v = (args[key] as? Number)?.toDouble() ?: reject("variable fragment settings")
        if (!v.isFinite() || v < 0.0) reject("invalid fragment settings")
    }
    return args
}

private fun BoundsNode.single(): BoundsNode = children.singleOrNull() ?: reject("expected one child")
private fun BoundsNode.ungroup(): BoundsNode =
    if (operator == "union" && labels.isEmpty()) single().ungroup() else this

// Both ends are enclosed independently. A plate must contain every cutter for
// every input, so compare the innermost plate faces with the outermost cuts.
private data class Span(val lo: RealInterval, val hi: RealInterval) {
    fun contains(b: Span) = lo.upper < b.lo.lower && hi.lower > b.hi.upper
    fun separate(b: Span) = hi.upper < b.lo.lower || b.hi.upper < lo.lower
}

private class Profile(val x: Span, val y: Span) {
    fun contains(b: Profile) = x.contains(b.x) && y.contains(b.y)
    fun separate(b: Profile) = x.separate(b.x) || y.separate(b.y)
}

private fun profile(source: BoundsNode, cutter: Boolean): Profile? {
    var node = source.ungroup()
    var x = zero
    var y = zero
    if (node.operator == "translate") {
        val v = node.args(listOf("v"))["v"] as? List<*> ?: reject("expected 2D translation")
        if (v.size != 2 && !(v.size == 3 && dimension(v[2]).let { it.lower == 0.0 && it.upper == 0.0 }))
            reject("expected 2D translation")
        x = dimension(v[0])
        y = dimension(v[1])
        node = node.single().ungroup()
    }
    if (node.children.isNotEmpty()) reject("expected a leaf")
    if (cutter && node.operator == "circle") {
        val args = node.args(listOf("r"), fragments + "d")
        val fn = (args["\$fn"] as? Number)?.toDouble() ?: reject("expected a fixed facet count")
        if (fn !in 3.0..256.0 || fn % 1.0 != 0.0) reject("expected 3 to 256 facets")
        if ("r" in args && "d" in args) reject("conflicting circle radii")
        val radius = if ("d" in args) dimension(args["d"]) * half else dimension(args.getOrDefault("r", 1))
        if (radius.lower <= 0.0) return null
        // A regular polygon with positive radius is a disk topologically.
        // Its enclosing square suffices for both strict separation tests.
        return Profile(Span(x - radius, x + radius), Span(y - radius, y + radius))
    }
    if (node.operator != "square") reject("expected a rectangular plate or a rectangular or circular cut")
    val args = node.args(listOf("size", "center"))
    val size = args.getOrDefault("size", 1)
    val center = args.getOrDefault("center", false) as? Boolean ?: reject("expected Boolean center")
    val dims = if (size is List<*>) size else listOf(size, size)
    if (dims.size != 2) reject("expected two dimensions")
    val (w, h) = dims.map(::dimension)
    if (w.lower <= 0.0 || h.lower <= 0.0) return null
    fun span(p: RealInterval, d: RealInterval) =
        if (center) Span(p - d * half, p + d * half) else Span(p, p + d)
    return Profile(span(x, w), span(y, h))
}

/**
 * The section is a disk minus n disjoint interior disks. Its product with
 * a nondegenerate interval has a single closed boundary of genus n. This
 * proof is for ideal CSG only; native tessellation may collapse small gaps.
 */
internal fun idealPlateGenus(roots: List<BoundsNode>, maxNodes: Int): Int? {
    val body = roots.singleOrNull()?.ungroup() ?: reject("expected one extrusion")
    if (body.operator != "linear_extrude") reject("expected straight extrusion")
    val args = body.args(listOf("height"), fragments + "center")
    if (args.getOrDefault("center", false) !is Boolean) reject("expected Boolean center")
    if (dimension(args["height"]).lower <= 0.0) return null
    val section = body.single().ungroup()
    val parts = if (section.operator == "difference" && section.labels.isEmpty()) section.children else listOf(section)
    val plate = profile(parts.firstOrNull() ?: reject("missing plate"), false) ?: return null
    val holes = mutableListOf<Profile>()
    var remaining = maxNodes
    fun subtract(node: BoundsNode): Boolean {
        if (node.operator == "union" && node.labels.isEmpty()) return node.children.all(::subtract)
        val hole = profile(node, true) ?: return false
        if (!plate.contains(hole)) return false
        if (holes.size >= remaining) throw DiagramBudgetExceeded("Ideal plate separation budget exceeded")
        remaining -= holes.size + 1
        if (holes.any { !it.separate(hole) }) return false
        holes.add(hole)
        return true
    }
    return if (parts.drop(1).all(::subtract)) holes.size else null
}
