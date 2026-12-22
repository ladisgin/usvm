package org.usvm.openscad

import org.usvm.approximation.RealInterval
import java.math.BigDecimal
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.tan

internal data class BoundsNode(
    val operator: String, val labels: List<*>, val values: List<*>, val children: List<BoundsNode>,
    val probeKey: ProbeKey? = null,
)

// Set inclusion in the profile plane. Inner rectangles hold for every parameter
// assignment; outer rectangles cover every possible result. All sets are regular
// closed (an edge or a point alone does not generate a solid of revolution).
private data class Rect(val left: Double, val bottom: Double, val right: Double, val top: Double) {
    val solid get() = left < right && bottom < top
    fun clip(b: Rect) = Rect(maxOf(left, b.left), maxOf(bottom, b.bottom), minOf(right, b.right), minOf(top, b.top))
    fun minus(b: Rect): List<Rect> {
        val cut = clip(b)
        if (!cut.solid) return listOf(this)
        return listOf(Rect(left, bottom, cut.left, top), Rect(cut.right, bottom, right, top),
            Rect(cut.left, bottom, cut.right, cut.bottom), Rect(cut.left, cut.top, cut.right, top)).filter { it.solid }
    }
    fun inset(d: Double) = Rect(left + d, bottom + d, right - d, top - d)
}

private const val profileWorkLimit = 256
private const val profileCoordinateLimit = 512.0
private const val profileGridScale = 65536
// 2021.01 planar booleans/offsets use a Clipper grid, then rotate_extrude
// sends vertices through float32. This guard exceeds a grid cell and two
// float32 ulps throughout the admitted range. Apply it at the geometry
// operation that introduces rounding, not only at the end of a CSG chain.
private const val profileSlack = 1.0 / 8192
private val fragmentLabels = setOf("\$fn", "\$fa", "\$fs")
private class NoProfileProof : RuntimeException(null, null, false, false)
private fun unknown(): Nothing = throw NoProfileProof()
private fun bounded(x: Double): Double = x.takeIf { abs(it) <= profileCoordinateLimit } ?: unknown()
private fun domain(x: Any?): RealInterval {
    val v = intervalBoundsOrNull(x) ?: (x as? Number)?.toDouble()?.let { d ->
        bounded(d)
        RealInterval(d, d)
    } ?: unknown()
    bounded(v.lower)
    bounded(v.upper)
    return v
}
private fun constant(x: Any?): Double = domain(x).let { if (it.lower == it.upper) it.lower else unknown() }
private fun rects(items: List<Rect>): List<Rect> {
    if (items.size > profileWorkLimit) unknown()
    return items.filter { it.solid }
}
private data class Cover(val inner: List<Rect>, val outer: List<Rect>) {
    fun union(b: Cover) = Cover(rects(inner + b.inner), rects(outer + b.outer))
    private fun intersect(a: List<Rect>, b: List<Rect>): List<Rect> {
        if (a.size * b.size > profileWorkLimit) unknown()
        return rects(a.flatMap { first -> b.map(first::clip) })
    }
    fun intersection(b: Cover) = Cover(intersect(inner, b.inner), intersect(outer, b.outer))
    private fun subtract(a: List<Rect>, b: List<Rect>): List<Rect> =
        b.fold(a) { remaining, cut -> rects(remaining.flatMap { it.minus(cut) }) }
    fun difference(b: Cover) = Cover(subtract(inner, b.outer), subtract(outer, b.inner))
    fun hull(): Cover {
        if (outer.isEmpty()) return this
        return Cover(inner, listOf(Rect(outer.minOf { it.left }, outer.minOf { it.bottom },
            outer.maxOf { it.right }, outer.maxOf { it.top })))
    }
}
private val emptyCover = Cover(emptyList(), emptyList())

// A coordinate exactly representable on both the 2D grid and float32 has
// an exact conversion. Other endpoints get an outward (or inward) allowance.
private fun guarded(v: Double, direction: Int): Double {
    bounded(v)
    if (onProfileGrid(v) && v.toFloat().toDouble() == v) return v
    return v + direction * profileSlack
}
private fun onProfileGrid(value: Double) = value * profileGridScale == Math.rint(value * profileGridScale)
private fun guarded(r: Rect, inward: Boolean): Rect {
    val d = if (inward) 1 else -1
    return Rect(guarded(r.left, d), guarded(r.bottom, d), guarded(r.right, -d), guarded(r.top, -d))
}
private fun BoundsNode.args(positional: List<String>, extra: Set<String> = emptySet()): Map<String, Any?> {
    if (labels.size != values.size) unknown()
    return geometryArguments(labels, values, positional, extra)
}
private fun noArgs(n: BoundsNode) {
    if (n.labels.isNotEmpty() || n.values.isNotEmpty()) unknown()
}
private fun vec2(v: Any?, allowZ: Boolean = false): List<Any?> {
    val v2 = v as? List<*> ?: unknown()
    if (v2.size != 2 && !(allowZ && v2.size == 3)) unknown()
    return v2
}

private fun primitive(n: BoundsNode): Cover {
    if (n.children.isNotEmpty()) unknown()
    if (n.operator == "square") {
        val args = n.args(listOf("size", "center"))
        val size = args.getOrDefault("size", 1)
        val dims = if (size is List<*>) vec2(size).map(::domain) else List(2) { domain(size) }
        val (w, h) = dims
        val center = args.getOrDefault("center", false) as? Boolean ?: unknown()
        fun square(x: Double, y: Double) =
            if (center) Rect(-x / 2, -y / 2, x / 2, y / 2) else Rect(0.0, 0.0, x, y)
        if (w.lower < 0 || h.lower < 0 || w.upper <= 0 || h.upper <= 0) unknown()
        return Cover(rects(listOf(guarded(square(w.lower, h.lower), true))),
            rects(listOf(guarded(square(w.upper, h.upper), false))))
    }
    val args = n.args(listOf("points", "paths", "convexity"))
    if ("paths" in args || "convexity" in args) unknown()
    val vertices = (args["points"] as? List<*>)?.map { vec2(it).map(::constant) } ?: unknown()
    if (vertices.size != 4 || vertices.distinct().size != 4) unknown()
    val xs = vertices.map { it[0] }.distinct().sorted()
    val ys = vertices.map { it[1] }.distinct().sorted()
    if (xs.size != 2 || ys.size != 2 || vertices.indices.any { i ->
            val a = vertices[i]
            val b = vertices[(i + 1) % 4]
            a[0] != b[0] && a[1] != b[1]
        }) unknown()
    val box = Rect(xs[0], ys[0], xs[1], ys[1])
    return Cover(rects(listOf(guarded(box, true))), rects(listOf(guarded(box, false))))
}

private fun transform(n: BoundsNode, source: (magnifies: Boolean) -> Cover): Cover {
    val v = n.args(listOf("v"))["v"]
    val xy = if (n.operator == "scale" && v !is List<*>) List(2) { constant(v) }
        else vec2(v, true).map(::constant)
    var sx = 1.0
    var sy = 1.0
    var dx = 0.0
    var dy = 0.0
    when (n.operator) {
        "scale" -> {
            sx = xy[0]
            sy = xy[1]
            if (sx == 0.0 || sy == 0.0) unknown()
        }
        "translate" -> {
            dx = xy[0]
            dy = xy[1]
            if (xy.getOrElse(2) { 0.0 } != 0.0) unknown()
        }
        "mirror" -> {
            // Only unit axes are used here: normalizing a tiny nonzero
            // vector can underflow and make OpenSCAD drop the transform.
            if (xy.getOrElse(2) { 0.0 } != 0.0 || abs(xy[0]) + abs(xy[1]) != 1.0 ||
                (xy[0] == 0.0) == (xy[1] == 0.0)) unknown()
            if (xy[0] != 0.0) sx = -1.0 else sy = -1.0
        }
    }
    fun map(r: Rect, inward: Boolean): Rect {
        val x1 = r.left * sx + dx
        val x2 = r.right * sx + dx
        val y1 = r.bottom * sy + dy
        val y2 = r.top * sy + dy
        return guarded(Rect(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2)), inward)
    }
    val src = source(abs(sx) > 1.0 || abs(sy) > 1.0)
    return Cover(rects(src.inner.map { map(it, true) }), rects(src.outer.map { map(it, false) }))
}

// Recognize a morphological opening of a rectangular profile. Rounding a
// rectangle leaves both axial middle strips, and cannot grow it. The two
// offset radii must be opposites for every valuation, not just share bounds.
private fun offsetRadius(n: BoundsNode): Any? {
    val args = n.args(listOf("r"), fragmentLabels)
    checkFragments(args)
    return args["r"] ?: unknown()
}
private fun checkFragments(args: Map<String, Any?>) {
    val fn = constant(args.getOrDefault("\$fn", 0))
    if (fn != 0.0 && (fn !in 3.0..256.0 || fn != Math.rint(fn))) unknown()
    for (key in listOf("\$fa", "\$fs")) if (key in args && constant(args[key]) < 0.01) unknown()
}
// Zero offset also sanitizes its input. Only carry a rectangle through it
// when all intermediate rectangles have corners separated on the native
// grid; enlarging a later scale cannot restore a contour already removed.
private fun stableRectangle(n: BoundsNode): Cover {
    val result = when (n.operator) {
        "square", "polygon" -> primitive(n)
        "union", "translate", "scale", "mirror", "offset" -> {
            val child = stableRectangle(n.children.singleOrNull() ?: unknown())
            when (n.operator) {
                "union" -> { noArgs(n); child }
                "offset" -> { if (constant(offsetRadius(n)) != 0.0) unknown(); child }
                else -> transform(n) { child }
            }
        }
        else -> unknown()
    }
    val inside = result.inner.singleOrNull() ?: unknown()
    if (!inside.inset(4 * profileSlack).solid) unknown()
    return result
}

private fun offset(n: BoundsNode): Cover {
    val positive = offsetRadius(n)
    if (n.children.size != 1) unknown()
    var child = n.children.single()
    if (domain(positive).let { it.lower == 0.0 && it.upper == 0.0 }) return stableRectangle(child)
    while (child.operator == "union" && child.children.size == 1) {
        noArgs(child)
        child = child.children.single()
    }
    if (child.operator != "offset" || child.children.size != 1) unknown()
    val negative = offsetRadius(child)
    val p = domain(positive)
    val m = domain(negative)
    if (p.lower < 0.0 || m.upper > 0.0) unknown()
    if (p.lower == p.upper && m.lower == m.upper) {
        if (p.lower != -m.lower) unknown()
    } else {
        val a = AffineValue.of(positive) ?: unknown()
        val b = AffineValue.of(negative) ?: unknown()
        val sum = a.subtractForm(b.negated())
        if (sum.coefficients.isNotEmpty() || sum.offset.abs() + sum.error > BigDecimal.valueOf(1e-10)) unknown()
    }
    val src = stableRectangle(child.children.single())
    // Restrict this transfer to a single rectangle; unions or holes can make
    // the erosion empty or disconnected. Require a robust interior core.
    val inside = src.inner.singleOrNull() ?: unknown()
    val outside = src.outer.singleOrNull() ?: unknown()
    val r = p.upper + 4 * profileSlack
    if (!inside.inset(r).solid) unknown()
    val strips = listOf(Rect(inside.left + r, inside.bottom, inside.right - r, inside.top),
        Rect(inside.left, inside.bottom + r, inside.right, inside.top - r))
    return Cover(rects(strips.map { it.inset(4 * profileSlack) }), listOf(outside.inset(-4 * profileSlack)))
}

private fun planar(n: BoundsNode): Cover = when (n.operator) {
    "square", "polygon" -> primitive(n)
    "offset" -> offset(n)
    "translate", "scale", "mirror" -> transform(n) { magnifies ->
        // A cover of a clipping result does not record features removed by
        // native cleanup earlier in the tree. Magnification can make such a
        // lost feature large enough to masquerade as a material witness.
        if (magnifies) stableRectangle(n.children.singleOrNull() ?: unknown())
        else n.children.fold(emptyCover) { a, b -> a.union(planar(b)) }
    }
    "union", "hull", "intersection", "difference" -> {
        noArgs(n)
        val children = n.children.map(::planar)
        when (n.operator) {
            "union", "hull" -> children.fold(emptyCover, Cover::union).let { if (n.operator == "hull") it.hull() else it }
            else -> children.reduceOrNull { a, b -> if (n.operator == "intersection") a.intersection(b) else a.difference(b) }
                ?: emptyCover
        }
    }
    else -> unknown()
}

// A convex profile with a material witness and an axis segment (or a
// robust gap to the axis) cannot produce a pinched solid of revolution.
private fun convex(n: BoundsNode): Boolean = when (n.operator) {
    "square", "polygon", "hull" -> true
    "translate", "scale", "mirror", "offset", "union" -> n.children.singleOrNull()?.let(::convex) == true
    "intersection" -> n.children.isNotEmpty() && n.children.all(::convex)
    else -> false
}

// Horizontal levels and the left vertical edge are exact on both native grids.
// Right endpoints share an enclosure with allowances for all prior conversions.
private data class Taper(val left: Double, val bottom: Double, val top: Double,
                         val rightMin: Double, val rightMax: Double) {
    fun stable(): Taper {
        listOf(left, bottom, top).forEach {
            bounded(it)
            if (!onProfileGrid(it)) unknown()
        }
        bounded(rightMin)
        bounded(rightMax)
        val height = top - bottom
        val narrow = rightMin - left
        val wide = rightMax - left
        // Lower bound on the distance of any corner to the line between its
        // neighbours, including after the uncertainty in the right endpoints.
        if (height <= 4 * profileSlack || narrow <= 4 * profileSlack ||
            height * narrow / hypot(height, wide) <= 4 * profileSlack
        ) unknown()
        return this
    }
}

private fun polygonTaper(n: BoundsNode): Taper {
    if (n.operator != "polygon" || n.children.isNotEmpty()) unknown()
    val args = n.args(listOf("points"))
    val points = args["points"] as? List<*> ?: unknown()
    if (points.size != 4) unknown()
    val vertices = points.map { point ->
        val (x, y) = vec2(point)
        domain(x) to constant(y)
    }
    fun onAxis(x: RealInterval) = x.lower == 0.0 && x.upper == 0.0
    val start = vertices.indices.firstOrNull { index ->
        onAxis(vertices[index].first) && onAxis(vertices[(index + 1) % 4].first)
    } ?: unknown()
    val (a, b, c, d) = List(4) { vertices[(start + it) % 4] }
    if (a.second != d.second || b.second != c.second) unknown()
    val bottom = minOf(a.second, b.second)
    val top = maxOf(a.second, b.second)

    return Taper(0.0, bottom, top, minOf(c.first.lower, d.first.lower) - profileSlack,
        maxOf(c.first.upper, d.first.upper) + profileSlack).stable()
}

private fun emptySquareMask(n: BoundsNode): Boolean = when (n.operator) {
    "union" -> { noArgs(n); n.children.size == 1 && emptySquareMask(n.children.single()) }
    "translate", "mirror", "scale" -> {
        transform(n) { emptyCover } // Validate the transform parameters.
        n.children.size == 1 && emptySquareMask(n.children.single())
    }
    "square" -> {
        val args = n.args(listOf("size", "center"))
        val size = args["size"]
        val dims = if (size is List<*>) vec2(size).map(::domain) else listOf(domain(size))
        n.children.isEmpty() && args.getOrDefault("center", false) is Boolean &&
            dims.all { it.lower >= 0.0 } && dims.any { it.upper == 0.0 }
    }
    else -> false
}

private fun taper(n: BoundsNode): Taper = when (n.operator) {
    "polygon" -> polygonTaper(n)
    "union", "offset", "translate", "scale" -> {
        val child = taper(n.children.singleOrNull() ?: unknown())
        when (n.operator) {
            "union" -> { noArgs(n); child }
            "offset" -> {
                if (constant(offsetRadius(n)) != 0.0) unknown()
                child.copy(rightMin = child.rightMin - profileSlack,
                    rightMax = child.rightMax + profileSlack).stable()
            }
            else -> {
                val v = n.args(listOf("v"))["v"]
                val scale = n.operator == "scale"
                val xy = if (scale && v !is List<*>) List(2) { constant(v) }
                    else vec2(v, true).map(::constant)
                // Integer scaling preserves grid-aligned edges. Translating
                // off grid would need an accumulated axial error bound.
                if (scale && xy.any { it <= 0 || it != Math.rint(it) }) unknown()
                if (!scale && (!xy.all(::onProfileGrid) || xy.getOrElse(2) { 0.0 } != 0.0)) unknown()
                if (listOf(child.left, child.bottom, child.top).any { it.toFloat().toDouble() != it }) unknown()
                fun x(a: Double) = if (scale) a * xy[0] else a + xy[0]
                fun y(a: Double) = if (scale) a * xy[1] else a + xy[1]
                Taper(x(child.left), y(child.bottom), y(child.top), x(child.rightMin) - profileSlack,
                    x(child.rightMax) + profileSlack).stable()
            }
        }
    }
    "difference" -> {
        noArgs(n)
        if (n.children.size != 2 || !emptySquareMask(n.children[1])) unknown()
        taper(n.children.first())
    }
    "intersection" -> {
        noArgs(n)
        if (n.children.size != 2) unknown()
        val (a, b) = n.children
        val first = try { taper(a) } catch (_: NoProfileProof) { null }
        val profile = first ?: taper(b)
        var windowNode = if (first == null) a else b
        while (windowNode.operator == "union") {
            noArgs(windowNode)
            windowNode = windowNode.children.singleOrNull() ?: unknown()
        }
        if (windowNode.operator != "square") unknown()
        val mask = stableRectangle(windowNode)
        val window = mask.inner.singleOrNull() ?: unknown()
        if (mask.outer != listOf(window)) unknown()
        // The window cuts only horizontal levels or the vertical left edge.
        // Its right edge must be inside every admissible sloped edge with
        // clearance. The resulting polygon is a stable exact rectangle.
        if (window.right > profile.rightMin - 4 * profileSlack) unknown()
        val left = maxOf(profile.left, window.left)
        Taper(left, maxOf(profile.bottom, window.bottom), minOf(profile.top, window.top),
            window.right, window.right).stable()
    }
    else -> unknown()
}

private fun BoundsNode.ungroup(): BoundsNode {
    var n = this
    while (n.operator == "union" && n.children.size == 1) {
        noArgs(n)
        n = n.children.single()
    }
    return n
}

private fun BoundsNode.operands(op: String, count: Int): List<BoundsNode> {
    val n = ungroup()
    if (n.operator != op || n.children.size != count) unknown()
    noArgs(n)
    return n.children.map { it.ungroup() }
}

private fun BoundsNode.vector(op: String): List<Any?> {
    if (operator != op || children.size != 1) unknown()
    val xy = vec2(args(listOf("v"))["v"], true)
    if (xy.size == 3 && constant(xy[2]) != 0.0) unknown()
    return xy
}

// Comparing interval endpoints alone would equate independent radii with the
// same domain. An affine form with zero error denotes an exact expression.
private fun sameCoordinate(a: Any?, b: Any?, negate: Boolean = false): Boolean {
    val x = AffineValue.of(a) ?: return false
    val y = AffineValue.of(b) ?: return false
    val delta = x.subtractForm(if (negate) y.negated() else y)
    return delta.coefficients.isEmpty() && delta.offset.signum() == 0 && delta.error.signum() == 0
}

private data class AxialSection(val base: Double, val rim: Any?, val height: Double, val bounds: Taper)

private fun axialSection(n: BoundsNode): AxialSection {
    val bounds = polygonTaper(n)
    if (bounds.bottom != 0.0) unknown()
    val points = n.args(listOf("points"))["points"] as List<*>
    val outer = points.map { vec2(it) }.filter { domain(it[0]).lower > 0 }
    val base = constant(outer.single { constant(it[1]) == 0.0 }[0])
    val rim = outer.single { constant(it[1]) == bounds.top }[0]
    if (!onProfileGrid(base) || !sameCoordinate(rim, rim)) unknown()
    return AxialSection(base, rim, bounds.top, bounds)
}

// Positive integer homothety about (radius,height), optionally passed through
// zero offsets. No clipping or quantization occurs between these three affine
// transforms in OpenSCAD 2021.01.
private fun cornerScale(n: BoundsNode, section: AxialSection, upper: Boolean): Double {
    var shift = n.ungroup()
    while (shift.operator == "offset") {
        if (constant(offsetRadius(shift)) != 0.0) unknown()
        shift = shift.children.singleOrNull()?.ungroup() ?: unknown()
    }
    val anchor = shift.vector("translate")
    val radius = if (upper) section.rim else section.base
    val level = if (upper) section.height else 0.0
    if (!sameCoordinate(anchor[0], radius) || constant(anchor[1]) != level) unknown()
    val scale = shift.children.single().ungroup()
    if (scale.operator != "scale" || scale.children.size != 1) unknown()
    val factor = constant(scale.args(listOf("v"))["v"])
    if (factor < 2 || factor != Math.rint(factor)) unknown()
    val back = scale.children.single().ungroup()
    val inverse = back.vector("translate")
    if (!sameCoordinate(inverse[0], radius, negate = true) || constant(inverse[1]) != -level) unknown()
    val source = axialSection(back.children.single().ungroup())
    if (source.base != section.base || source.height != section.height || !sameCoordinate(source.rim, section.rim)) unknown()
    return factor
}

// A rectangular side notch ending at y=0 and spanning the sloped edge.
// square is already sanitized and its translation precedes conversion to
// the Clipper grid. In particular dy + height is checked as binary64.
private data class Notch(val x: Double, val y: Double, val width: Any?, val depth: Double)

private fun notch(n: BoundsNode, reflected: Boolean): Notch {
    val d = n.vector("translate").map(::constant)
    var mask = n.children.single().ungroup()
    if (reflected) {
        val normal = mask.vector("mirror").map(::constant)
        if (normal[0] != 0.0 || abs(normal[1]) != 1.0) unknown()
        mask = mask.children.single().ungroup()
    }
    if (mask.operator != "square" || mask.children.isNotEmpty()) unknown()
    val args = mask.args(listOf("size", "center"))
    if (args.getOrDefault("center", false) != false) unknown()
    val size = vec2(args["size"])
    return Notch(d[0], d[1], size[0], constant(size[1]))
}

private fun sideNotch(n: Notch, section: AxialSection, factor: Double, gap: Double) {
    val width = domain(n.width)
    val leftLower = (1 - factor) * section.base
    if (n.y + n.depth != 0.0 || n.depth <= gap || n.depth + gap >= (factor - 1) * section.height ||
        n.x >= -gap || n.x <= leftLower + gap ||
        n.x + width.lower <= section.base + gap || n.x + width.upper >= profileCoordinateLimit ||
        // Slope is at most one. Leave positive radial material below the notch.
        section.base - n.depth <= gap + factor / profileGridScale
    ) unknown()
}

private data class CornerOpening(val radius: Double, val scaled: BoundsNode)

private fun matchedOpening(n: BoundsNode): CornerOpening {
    if (n.operator != "offset") unknown()
    val radius = constant(offsetRadius(n))
    if (radius <= 0 || !onProfileGrid(radius)) unknown()
    val inset = n.children.singleOrNull()?.ungroup() ?: unknown()
    if (inset.operator != "offset" || constant(offsetRadius(inset)) != -radius) unknown()
    val fn = constant(n.args(listOf("r"), fragmentLabels).getOrDefault("\$fn", 0))
    if (fn !in 8.0..32.0) unknown()
    return CornerOpening(radius, inset.children.singleOrNull()?.ungroup() ?: unknown())
}

private fun roundedSupportSlack(section: AxialSection, scale: Double, radius: Double,
                                bottomCut: Notch, topCut: Notch): Double {
    val rim = domain(section.rim)
    val h = section.height
    val b = section.base
    val grid = 1.0 / profileGridScale
    val room = 64 * grid
    // At slope <= 1/3 a convex trapezoid eroded by r has horizontal ends
    // shortened by at most (sqrt(1+s²)+s)*r on the sloping side.
    // Outward round joins retain the endpoints translated by the original
    // horizontal normals. Their next vertices turn by >= pi/32; this keeps
    // their height drop r*(1-cos(pi/32)) above the cleaning tolerance.
    if (radius < 4096 * grid || scale !in 3.0..32.0 || b !in 2.75 * radius..4 * radius ||
        rim.lower < b + 0.25 * radius || h !in 8 * radius..16 * radius || rim.upper - b > h / 3 ||
        scale * grid + room >= radius / 16 || h >= 64 || rim.upper >= 64
    ) unknown()
    val lip = topCut.y - h
    if (topCut.depth != radius || lip <= room || lip > radius / 32 ||
        -topCut.x !in room..radius / 32 || -bottomCut.x !in room..radius / 32 ||
        bottomCut.depth > radius / 32 || bottomCut.x + domain(bottomCut.width).lower <= b + room
    ) unknown()
    // The reflected rectangle must span the moving side even at h+lip.
    // Subtract symbolic coordinates before taking bounds: the width can be
    // max(base,rim)+padding. Leave room for both grid conversions.
    val width = domain(topCut.width)
    val margin = lip / 3 - topCut.x + room
    if (topCut.x + width.upper >= profileCoordinateLimit) unknown()
    if (width.lower - rim.upper <= margin) {
        val excess = (AffineValue.of(topCut.width) ?: unknown()).subtractForm(AffineValue.of(section.rim) ?: unknown())
        if (excess.coefficients.isNotEmpty() || excess.offset - excess.error <= BigDecimal(margin)) unknown()
    }

    // Each notch reaches the exterior. In the central strip the union has
    // two pairs of tips, at (-e,0)/(-e,-depth) and (-e',h)/(-e',h+lip).
    // Their short connecting walls are vertical. The edges on either side
    // extend horizontally to the right, beyond 'arm'. The right-hand path
    // between the inner tips stays beyond arm: below the rounded corner its
    // edges have slope dx/dy <= 1/3; at the corner they stay within 2r of
    // the source edge. Include transform, clipping and offset grid errors.
    val arm = b - 2.1 * radius - (scale + 64) * grid
    // A convex four-sided opening with <=32 fragments has <=38 vertices
    // (sum of exterior turns = 2*pi, nearest-integer step counts, plus four
    // arc endpoints). The notch adds at most four, and the other notched
    // trapezoid has eight. Its horizontal edges at scale*h and h+lip
    // are strictly above the rounded branch (max y=h), so only six can
    // cross it. Even counting each crossing twice gives 42+8+2*42*6=554.
    val unionVertices = 560
    val clipVertices = 9 * unionVertices + 4 // four sides, up to two copies of each crossing
    // Removing the current radial neighbour can turn a ray from a fixed tip
    // only by this sine bound. For a triangle with radial sides a,b >= arm,
    // CleanPolygon's near-collinearity test bounds its doubled area by
    // 1.415 cells times its longest side (<=a+b). Close-point removal obeys
    // the same bound. A double removal cannot span a tip: its partner and
    // all other vertices are more than the cleaning distance away.
    val perVertex = asin(2 * 1.416 * grid / arm)
    val unionAngle = unionVertices * perVertex
    // Exclude a pi reversal of the two exterior rays. Above h+lip the two
    // isolated maximum-height corners at scale*h guard the upper path.
    // Any leftward neighbour of the lower exterior ray is at least h-3r
    // away vertically. Near either lip the other side of the notch is a
    // wall longer than 64 cells, transverse to the nearly horizontal rays.
    if (2 * unionAngle >= atan((h - 3 * radius) / (scale * rim.upper + room))) unknown()
    // The exterior rays start one lip beyond a source cap and can re-enter
    // it further right. Their intersection with the cap, even after grid
    // conversion, must be outside this strip adjacent to the axis. The
    // opposite cap is further than the strip width from either axis tip.
    val reach = maxOf(-bottomCut.x, -topCut.x) + 2 * grid
    val exteriorDistance = (minOf(lip, bottomCut.depth) - 3 * grid) / tan(unionAngle) - reach
    val clipArm = minOf(arm, h / 2, exteriorDistance) - 3 * grid
    if (clipArm <= room) unknown()
    // Rounding the clip intersections can perturb both ends of the initial
    // radial edge. Subsequent removals have the same area bound; here x>=0
    // precludes a pi reversal. Before either axis endpoint could be removed,
    // it still has its vertical partner and a radial edge within pi/4.
    val clipTurn = asin(2 * 1.416 * grid / clipArm)
    if (unionAngle + (clipVertices + 2) * clipTurn >= Math.PI / 4) unknown()
    // Each protected ray starts at its exact cap level just left of x=0.
    // Before the first possible radial vertex it intersects the axis once.
    // Source clipping rounds this intersection on the vertical grid line;
    // its horizontal edge cannot introduce an extra near-axis turn since
    // the ray leaves its cap monotonically. The final axis corners each
    // have one long vertical side and a radial neighbour to the right.
    // The final angle budget above keeps both corners transverse during
    // cleanup, so the hull retains both as material witnesses.
    return reach * tan(unionAngle) + 3 * grid + profileSlack
}

// Clip a union of two copies enlarged about opposite ends of the sloped
// side to their common source, then take its convex hull. This certificate
// supplies axial supports only; it is not a replacement polygon for use
// beneath another offset or transform.
private fun clippedCornerHull(n: BoundsNode): Pair<Taper, Double> {
    val intersection = n.operands("hull", 1).single().operands("intersection", 2)
    val poly = intersection.singleOrNull { it.operator == "polygon" } ?: unknown()
    val section = axialSection(poly)
    val copies = intersection.single { it !== poly }.operands("union", 2)
        .map { it.operands("difference", 2) }
    val sharp = copies.singleOrNull { emptySquareMask(it[1]) }
    val lower = sharp ?: copies.singleOrNull {
        it[1].operator == "translate" && it[1].children.singleOrNull()?.ungroup()?.operator == "mirror"
    } ?: unknown()
    val upper = copies.single { it !== lower }
    val factor = cornerScale(lower[0], section, upper = false)
    val opening = if (sharp == null) matchedOpening(upper[0]) else null
    if (cornerScale(opening?.scaled ?: upper[0], section, upper = true) != factor) unknown()
    val b = section.base
    val t = domain(section.rim)
    val h = section.height
    val gap = 32 * profileSlack
    if (b <= gap || h <= gap || t.lower <= b + gap || t.upper > 2 * b ||
        t.upper - b >= h || factor * t.upper >= profileCoordinateLimit || factor * h >= profileCoordinateLimit
    ) unknown()
    // With q = floor(t*S)/S, both the grid-aligned base and q subtract t
    // exactly (Sterbenz). If t != q the downward shift (factor-1)*(t-q)
    // exceeds the binary64 error of the multiply and final addition, so
    // truncation cannot put either upper right endpoint beyond the ideal
    // grid-aligned homothety about q. For t=q every operation is exact.
    val product = factor * (t.upper - b)
    val extent = maxOf(b, t.upper, product)
    if (Math.ulp(product) + Math.ulp(extent) >= (factor - 1) * Math.ulp(t.lower)) unknown()
    val bottomCut = notch(upper[1], reflected = false)
    sideNotch(bottomCut, section, factor, gap)
    if (opening != null) {
        val slack = roundedSupportSlack(section, factor, opening.radius, bottomCut, notch(lower[1], reflected = true))
        return section.bounds to slack
    }
    // The lower right edge coincides on the integer grid with the source
    // edge. At y=0 the upper right edge is cut and rounded to a coordinate
    // no larger than b; at y=h it is no larger than q. Its linear segment
    // between them therefore stays behind the lower edge. The notch leaves
    // a long horizontal union edge from its negative x to b at y=0. The
    // left boundary of the union remains strictly left of the axis up to h.
    // Clipping to the source retains both axial corners and radial caps.
    return section.bounds to profileSlack
}

private fun taperedZBounds(n: BoundsNode): Pair<RealInterval, RealInterval> {
    val (shape, slack) = if (n.ungroup().operator == "hull") clippedCornerHull(n) else taper(n) to profileSlack
    // This rotation transfer is restricted to a profile meeting the axis.
    if (shape.left != 0.0) unknown()
    return RealInterval(shape.bottom - slack, shape.bottom + slack) to RealInterval(shape.top - slack, shape.top + slack)
}

private fun revolve(n: BoundsNode): Pair<RealInterval, RealInterval> {
    if (n.operator == "union") {
        noArgs(n)
        return revolve(n.children.singleOrNull() ?: unknown())
    }
    if (n.operator != "rotate_extrude") unknown()
    // In OpenSCAD 2021.01 the leading positional slots are the legacy
    // DXF file/layer, even when a child profile is present.
    if (n.labels.any { it == null }) unknown()
    val args = n.args(listOf("angle", "convexity"), fragmentLabels)
    checkFragments(args)
    if (constant(args.getOrDefault("angle", 360)) != 360.0) unknown()
    if ("convexity" in args && constant(args["convexity"]) < 1.0) unknown()
    val child = n.children.singleOrNull() ?: unknown()
    val profile = try {
        planar(child)
    } catch (_: NoProfileProof) {
        // Automatic tessellation uses the larger radius. Too many fragments
        // can collapse the smaller ring when the 3D mesh is quantized.
        if (constant(args.getOrDefault("\$fn", 0)) == 0.0) unknown()
        return taperedZBounds(child)
    }
    val exactRectangle = profile.inner.size == 1 && profile.inner == profile.outer
    if (!exactRectangle && !convex(child)) unknown()
    if (profile.inner.isEmpty() || profile.outer.isEmpty()) unknown()
    if (profile.outer.minOf { it.left } < 0.0 && profile.outer.maxOf { it.right } > 0.0) unknown()
    // Reject sub-grid witness slivers. Volume requires positive radial and
    // axial extent, even when a bound is attained on the axis of revolution.
    val material = profile.inner.filter {
        it.right - it.left > 4 * profileSlack && it.top - it.bottom > 4 * profileSlack
    }
    if (material.isEmpty()) unknown()
    val left = profile.outer.minOf { it.left }
    val right = profile.outer.maxOf { it.right }
    val separated = left > 4 * profileSlack || right < -4 * profileSlack
    val axisSegment = material.any { it.left <= 0 && it.right >= 0 }
    if (!separated && !axisSegment) unknown()
    return RealInterval(profile.outer.minOf { it.bottom } - profileSlack, material.minOf { it.bottom } + profileSlack) to
        RealInterval(material.maxOf { it.top } - profileSlack, profile.outer.maxOf { it.top } + profileSlack)
}

internal fun symbolicZBounds(roots: List<BoundsNode>): Pair<RealInterval, RealInterval>? = try {
    revolve(BoundsNode("union", emptyList<Any>(), emptyList<Any>(), roots))
} catch (_: NoProfileProof) {
    null
} catch (_: UnsupportedOperationException) {
    null
}
